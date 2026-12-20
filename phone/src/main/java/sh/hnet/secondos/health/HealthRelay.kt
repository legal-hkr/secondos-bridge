package sh.hnet.secondos.health

import android.content.Context
import android.util.Log
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.MutablePreferences
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.emptyPreferences
import androidx.datastore.preferences.core.longPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import sh.hnet.secondos.link.WatchRecord
import sh.hnet.secondos.link.WatchStore
import sh.hnet.secondos.protocol.crypto.CryptoFailure
import sh.hnet.secondos.protocol.wire.HealthSegments
import sh.hnet.secondos.protocol.wire.HealthTaken
import sh.hnet.secondos.protocol.wire.HealthWanted
import sh.hnet.secondos.protocol.wire.Message
import java.io.IOException

internal val Context.healthData: DataStore<Preferences> by preferencesDataStore("health")

/**
 * Whether what the watch measured is written to Health Connect, as the pages show it (SPEC §4.15): [available] – the
 * phone has Health Connect; [wanted] – writing was turned on; [granted] – the permissions to write are there (they
 * can be taken away on Health Connect's own pages, which shows as a problem, not as "off"); [lastWritten] – when
 * something was last written (ms since the epoch), 0 for never.
 */
data class HealthForwarding(val available: Boolean, val wanted: Boolean, val granted: Boolean, val lastWritten: Long) {
    /** The phone takes the watch's data and writes them down. */
    val on: Boolean get() = available && wanted && granted
}

/**
 * The watch's health data on their way to Health Connect (health LOGIKA §29): the phone tells the watch whether it
 * takes them ([HealthWanted]), writes down the quarters of an hour the watch then sends ([HealthSegments]) and says
 * how many of them it took ([HealthTaken]). It keeps nothing of them itself – only whether writing is on and when it
 * last wrote – and nothing of them reaches the log. Off until turned on (the page "Dane o zdrowiu").
 */
class HealthRelay(private val context: Context, private val store: WatchStore, private val scope: CoroutineScope) {
    private val connect = HealthConnect(context)

    /** Counted up when the permissions may have changed: they are read anew with every state. */
    private val looked = MutableStateFlow(0)

    private val saved: Flow<Preferences> = context.healthData.data.catch { if (it is IOException) emit(emptyPreferences()) else throw it }

    /** Null until read. */
    val state: StateFlow<HealthForwarding?> = combine(saved, looked) { prefs, _ -> forwarding(prefs) }.stateIn(scope, SharingStarted.Eagerly, null)

    private sealed interface Event {
        class Up(val send: suspend (Message) -> Unit) : Event
        class Down(val send: suspend (Message) -> Unit) : Event
        class Segments(val message: HealthSegments, val send: suspend (Message) -> Unit) : Event
        data object Changed : Event
    }

    /** Everything about the session in one place, one after another: a write is finished before the next message is looked at. */
    private val events = Channel<Event>(Channel.UNLIMITED)

    init {
        scope.launch { run() }
        scope.launch { state.filterNotNull().map { it.on }.distinctUntilChanged().collect { events.send(Event.Changed) } }
    }

    private fun forwarding(prefs: Preferences): HealthForwarding =
        HealthForwarding(connect.available, wanted = prefs[ON] == true, granted = connect.granted(), lastWritten = prefs[LAST_WRITTEN] ?: 0)

    /** As it is this moment, the permissions read anew. */
    private suspend fun now(): HealthForwarding = forwarding(saved.first())

    // ---- The page ----

    /** Turned on – by the page, once the permissions are given – or off. What was written stays in Health Connect. */
    fun setOn(on: Boolean) {
        scope.launch {
            edit { it[ON] = on }
            looked.update { it + 1 }
        }
    }

    /** The permissions may have changed: a page is back in front, Health Connect refused a write. */
    fun refresh() {
        looked.update { it + 1 }
    }

    /**
     * A backup restored, or the defaults (off). On without the permissions – a backup from another phone – shows as
     * the problem it is, on the watch's page too. False when it couldn't be written.
     */
    suspend fun restore(on: Boolean): Boolean = withContext(NonCancellable) {
        val written = edit { it[ON] = on }
        looked.update { it + 1 }
        written
    }

    private suspend fun edit(change: (MutablePreferences) -> Unit): Boolean = try {
        context.healthData.edit(change)
        true
    } catch (e: IOException) {
        false
    }

    // ---- The session ----

    /** A session with a watch that speaks the health service is up. */
    fun onSession(send: suspend (Message) -> Unit) {
        events.trySend(Event.Up(send))
    }

    fun onSessionEnded(send: suspend (Message) -> Unit) {
        events.trySend(Event.Down(send))
    }

    fun onSegments(message: HealthSegments, send: suspend (Message) -> Unit) {
        events.trySend(Event.Segments(message, send))
    }

    private suspend fun run() {
        var session: (suspend (Message) -> Unit)? = null
        // What this session's watch was last told
        var told: Boolean? = null
        for (event in events) {
            when (event) {
                is Event.Up -> {
                    session = event.send
                    told = null
                }
                is Event.Down -> if (session === event.send) {
                    session = null
                    told = null
                }
                is Event.Segments -> if (session === event.send) take(event.message, event.send)
                Event.Changed -> Unit
            }
            // The watch hears whether the phone takes its data: at the session's start and whenever that changes
            val send = session ?: continue
            val on = now().on
            if (told != on && say(send, HealthWanted(on))) told = on
        }
    }

    /** Writes down what can be written of [message] and tells the watch how many of its quarters are taken. */
    private suspend fun take(message: HealthSegments, send: suspend (Message) -> Unit) {
        var taken = 0
        if (now().on) {
            val plan = HealthWrites.plan(message.segments, System.currentTimeMillis())
            // Health Connect answers within a moment, or the quarters wait on the watch: a write that never came back
            // would hold up everything after it. One that arrives after all is the same records again, by their names
            val outcome = if (plan.writes.isEmpty()) HealthConnect.Outcome.WRITTEN else {
                val watch = watch()
                withTimeoutOrNull(WRITE_TIMEOUT_MS) { connect.write(plan.writes, watch?.manufacturer, watch?.model) } ?: HealthConnect.Outcome.FAILED
            }
            // Only what went wrong is logged: a line for every message would tell when there were steps
            when (outcome) {
                HealthConnect.Outcome.WRITTEN -> {
                    taken = plan.taken
                    if (plan.writes.isNotEmpty()) edit { it[LAST_WRITTEN] = System.currentTimeMillis() }
                }
                HealthConnect.Outcome.NOT_PERMITTED -> {
                    Log.i(TAG, "Health: not permitted")
                    refresh()
                }
                HealthConnect.Outcome.FAILED -> Log.i(TAG, "Health: not written")
            }
        }
        say(send, HealthTaken(message.token, taken))
    }

    /** The watch as it names itself, for the records; null when its record can't be read. */
    private suspend fun watch(): WatchRecord? = try {
        store.current()
    } catch (e: IOException) {
        null
    }

    /** False when the message didn't leave: the session went meanwhile. */
    private suspend fun say(send: suspend (Message) -> Unit, message: Message): Boolean = try {
        send(message)
        true
    } catch (_: IOException) {
        false
    } catch (_: CryptoFailure) {
        false
    }

    private companion object {
        const val TAG = "HealthRelay"
        const val WRITE_TIMEOUT_MS = 30_000L
        val ON = booleanPreferencesKey("on")
        val LAST_WRITTEN = longPreferencesKey("last_written")
    }
}
