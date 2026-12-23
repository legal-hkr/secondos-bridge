package sh.hnet.secondos.health

import android.content.Context
import android.util.Log
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.MutablePreferences
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.emptyPreferences
import androidx.datastore.preferences.core.intPreferencesKey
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
import sh.hnet.secondos.protocol.wire.BlobAssembler
import sh.hnet.secondos.protocol.wire.BlobChunk
import sh.hnet.secondos.protocol.wire.BlobRequest
import sh.hnet.secondos.protocol.wire.HealthKinds
import sh.hnet.secondos.protocol.wire.HealthSegments
import sh.hnet.secondos.protocol.wire.HealthTaken
import sh.hnet.secondos.protocol.wire.HealthWanted
import sh.hnet.secondos.protocol.wire.HealthWorkout
import sh.hnet.secondos.protocol.wire.HealthWorkoutTaken
import sh.hnet.secondos.protocol.wire.Message
import sh.hnet.secondos.protocol.wire.WorkoutData
import java.io.IOException
import java.time.ZoneId

internal val Context.healthData: DataStore<Preferences> by preferencesDataStore("health")

/**
 * Whether what the watch measured is written to Health Connect, as the pages show it (SPEC §4.15): [available] – the
 * phone has Health Connect; [wanted] – writing was turned on; [kinds] – the kinds of data the app is permitted to
 * write ([HealthKinds] as bits; the permissions can be taken away on Health Connect's own pages, which shows as a
 * problem, not as "off"); [asked] – the kinds whose permissions the app has asked for; [lastWritten] – when something
 * was last written (ms since the epoch), 0 for never.
 */
data class HealthForwarding(val available: Boolean, val wanted: Boolean, val kinds: Int, val asked: Int, val lastWritten: Long) {
    /** The phone takes the watch's data and writes down what it may of them. */
    val on: Boolean get() = available && wanted && kinds != 0

    /** Writing is turned on and the app may write nothing, or not every kind of data. */
    val nothingPermitted: Boolean get() = available && wanted && kinds == 0
    val partlyPermitted: Boolean get() = on && kinds != HealthKinds.ALL

    /**
     * The kinds to ask for without being asked to: writing is on, and their permissions are missing and were never
     * asked for – a kind that came with an update of the app, or everything after a backup from another phone. Once
     * (owner's D124): what was refused stays refused until the switch or Health Connect's own pages are used.
     */
    val toAsk: Int get() = if (available && wanted) HealthKinds.ALL and kinds.inv() and asked.inv() else 0
}

/**
 * The watch's health data on their way to Health Connect (health LOGIKA §29): the phone tells the watch whether it
 * takes them and which kinds of them it may write ([HealthWanted]), writes down the quarters of an hour and the heart
 * rate the watch then sends ([HealthSegments]) and says how much of them it took ([HealthTaken]). A workout that is
 * over is named to it ([HealthWorkout]); it asks for the rest by that name and writes it down once it is whole. It
 * keeps nothing of them itself – only whether writing is on, what it has asked for and when it last wrote – and nothing of them reaches the log.
 * Off until turned on (the page "Dane o zdrowiu").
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
        class Workout(val message: HealthWorkout, val send: suspend (Message) -> Unit) : Event
        class Piece(val chunk: BlobChunk, val send: suspend (Message) -> Unit) : Event
        data object Changed : Event
    }

    /** Everything about the session in one place, one after another: a write is finished before the next message is looked at. */
    private val events = Channel<Event>(Channel.UNLIMITED)

    /** A workout on its way: what the watch called it, and what has come of it. */
    private class Incoming(val message: HealthWorkout) {
        val pieces = BlobAssembler()
    }

    /** Set by the events' own coroutine; also looked at by the link, whose other pictures and lists are no matter here. */
    @Volatile private var incoming: Incoming? = null

    init {
        scope.launch { run() }
        scope.launch { state.filterNotNull().map { it.toWatch() }.distinctUntilChanged().collect { events.send(Event.Changed) } }
    }

    private fun forwarding(prefs: Preferences): HealthForwarding =
        HealthForwarding(connect.available, wanted = prefs[ON] == true, kinds = connect.kinds(), asked = prefs[ASKED] ?: 0, lastWritten = prefs[LAST_WRITTEN] ?: 0)

    /** What the watch is told: whether its data are taken, and which kinds of them are written down. */
    private fun HealthForwarding.toWatch(): HealthWanted = if (on) HealthWanted(true, kinds) else HealthWanted(false)

    /** As it is this moment, the permissions read anew. */
    private suspend fun now(): HealthForwarding = forwarding(saved.first())

    // ---- The page ----

    /** Turned on – by the page, once a permission is given – or off. What was written stays in Health Connect. */
    fun setOn(on: Boolean) {
        scope.launch {
            edit { it[ON] = on }
            looked.update { it + 1 }
        }
    }

    /** The page asks for the permissions of [kinds] now: remembered, so that it never asks for them again by itself. */
    fun setAsked(kinds: Int) {
        scope.launch { edit { it[ASKED] = (it[ASKED] ?: 0) or kinds } }
    }

    /** The app may write some kind of data this moment. */
    fun permitted(): Boolean = connect.kinds() != 0

    /** The permissions may have changed: a page is back in front, Health Connect refused a write. */
    fun refresh() {
        looked.update { it + 1 }
    }

    /**
     * A backup restored, or the defaults (off). On without the permissions – a backup from another phone – shows as
     * the problem it is, on the watch's page too, and the page "Dane o zdrowiu" asks for them when it is next opened.
     * False when it couldn't be written.
     */
    suspend fun restore(on: Boolean): Boolean = withContext(NonCancellable) {
        val written = edit {
            it[ON] = on
            it.remove(ASKED)
        }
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

    fun onWorkout(message: HealthWorkout, send: suspend (Message) -> Unit) {
        events.trySend(Event.Workout(message, send))
    }

    /** A piece of something the phone asked the watch for: a workout, if it is one of its own. */
    fun onChunk(chunk: BlobChunk, send: suspend (Message) -> Unit) {
        if (chunk.hash == incoming?.message?.hash) events.trySend(Event.Piece(chunk, send))
    }

    private suspend fun run() {
        var session: (suspend (Message) -> Unit)? = null
        // What this session's watch was last told
        var told: HealthWanted? = null
        for (event in events) {
            when (event) {
                is Event.Up -> {
                    session = event.send
                    told = null
                    incoming = null
                }
                is Event.Down -> if (session === event.send) {
                    session = null
                    told = null
                    incoming = null
                }
                is Event.Segments -> if (session === event.send) take(event.message, event.send)
                is Event.Workout -> if (session === event.send) ask(event.message, event.send)
                is Event.Piece -> if (session === event.send) take(event.chunk, event.send)
                Event.Changed -> Unit
            }
            // The watch hears whether the phone takes its data, and which kinds: at the session's start and whenever
            // that changes
            val send = session ?: continue
            val wanted = now().toWatch()
            // Nothing of a workout that won't be written is kept
            if (!wanted.wanted) incoming = null
            if (told != wanted && say(send, wanted)) told = wanted
        }
    }

    /** Writes down what can be written of [message] and tells the watch how much of it is taken. */
    private suspend fun take(message: HealthSegments, send: suspend (Message) -> Unit) {
        val state = now()
        // With the kinds they were written with: the watch keeps what this phone has of everything
        var answer = HealthTaken(message.token, kinds = state.kinds)
        if (state.on) {
            val now = System.currentTimeMillis()
            val quarters = HealthWrites.quarters(message.segments, now)
            val heart = HealthWrites.heart(message.heart, now)
            val resting = HealthWrites.resting(message.resting, now, ZoneId.systemDefault())
            // The time, but never lower than the last one used: Health Connect keeps what has the higher version, and
            // on a phone whose clock was set back a day's new resting rate would be dropped without a word (review)
            val version = maxOf(now, (saved.first()[RESTING_VERSION] ?: 0) + 1)
            if (resting.writes.isNotEmpty()) edit { it[RESTING_VERSION] = version }
            val batch = HealthBatch(quarters.writes, heart.writes, resting.writes, version)
            // Health Connect answers within a moment, or all of it waits on the watch: a write that never came back
            // would hold up everything after it. One that arrives after all is the same records again, by their names
            val outcome = if (batch.empty) HealthConnect.Outcome.WRITTEN else {
                val watch = watch()
                withTimeoutOrNull(WRITE_TIMEOUT_MS) { connect.write(batch, state.kinds, watch?.manufacturer, watch?.model) } ?: HealthConnect.Outcome.FAILED
            }
            // Only what went wrong is logged: a line for every message would tell when there were steps
            when (outcome) {
                HealthConnect.Outcome.WRITTEN -> {
                    answer = answer.copy(taken = quarters.taken, heart = heart.taken, resting = resting.taken)
                    if (!batch.empty) edit { it[LAST_WRITTEN] = System.currentTimeMillis() }
                }
                HealthConnect.Outcome.NOT_PERMITTED -> {
                    Log.i(TAG, "Health: not permitted")
                    refresh()
                }
                HealthConnect.Outcome.REFUSED, HealthConnect.Outcome.FAILED -> Log.i(TAG, "Health: not written")
            }
        }
        say(send, answer)
    }

    /** Asks for the workout the watch named, if it can be written down now. */
    private suspend fun ask(message: HealthWorkout, send: suspend (Message) -> Unit) {
        val state = now()
        if (state.on && state.kinds and HealthKinds.WORKOUTS != 0) {
            incoming = Incoming(message)
            say(send, BlobRequest(message.hash))
        } else {
            incoming = null
            say(send, HealthWorkoutTaken(message.token, kinds = state.kinds))
        }
    }

    /** The next piece of the workout asked for; with the last it is written down, and the watch is told. */
    private suspend fun take(chunk: BlobChunk, send: suspend (Message) -> Unit) {
        val coming = incoming?.takeIf { it.message.hash == chunk.hash } ?: return
        val whole = coming.pieces.add(chunk)
        if (whole == null && chunk.offset + chunk.data.size < chunk.total) return
        incoming = null
        val state = now()
        // Not whole with its last piece, or the watch has it no more: said at once, so that the watch doesn't wait for a word
        val taken = whole != null && state.on && state.kinds and HealthKinds.WORKOUTS != 0 && write(whole, state.kinds)
        say(send, HealthWorkoutTaken(coming.message.token, taken, state.kinds))
    }

    /** False when the workout in [bytes] is to come again. What is none, or can't be written at all, isn't: it would come for ever, and the ones after it never. */
    private suspend fun write(bytes: ByteArray, kinds: Int): Boolean {
        val data = WorkoutData.decode(bytes)
        if (data == null) {
            Log.w(TAG, "Workout: not one")
            return true
        }
        val plan = HealthWrites.workout(data, System.currentTimeMillis())
        val write = plan.write ?: return plan.taken
        val watch = watch()
        return when (withTimeoutOrNull(WRITE_TIMEOUT_MS) { connect.write(write, kinds, watch?.manufacturer, watch?.model) } ?: HealthConnect.Outcome.FAILED) {
            HealthConnect.Outcome.WRITTEN -> {
                edit { it[LAST_WRITTEN] = System.currentTimeMillis() }
                true
            }
            HealthConnect.Outcome.NOT_PERMITTED -> {
                Log.i(TAG, "Workout: not permitted")
                refresh()
                false
            }
            HealthConnect.Outcome.REFUSED -> {
                Log.w(TAG, "Workout: refused")
                true
            }
            HealthConnect.Outcome.FAILED -> {
                Log.i(TAG, "Workout: not written")
                false
            }
        }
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
        val ASKED = intPreferencesKey("asked")
        val LAST_WRITTEN = longPreferencesKey("last_written")
        val RESTING_VERSION = longPreferencesKey("resting_version")
    }
}
