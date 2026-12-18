package sh.hnet.secondos.notifications

import android.app.NotificationManager
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.util.Log
import androidx.core.content.ContextCompat
import androidx.core.content.edit
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.launch
import sh.hnet.secondos.protocol.crypto.CryptoFailure
import sh.hnet.secondos.protocol.sync.DndSync
import sh.hnet.secondos.protocol.wire.DndState
import sh.hnet.secondos.protocol.wire.Message
import java.io.IOException

/**
 * The phone's Do Not Disturb shared with the watch (SPEC §4.9, LOGIKA-3 §7): while "Razem z telefonem" is on and the
 * app has Do Not Disturb access, turning it on or off on either device does the same on the other ([DndSync]). On is
 * any filter but "all"; the watch's "on" is set here as priority only. Without the switch or the access the phone
 * neither sends its state nor takes the watch's, and the watch keeps its own.
 *
 * The phone's changes are followed whether shared or not: when its state last changed must be known once it is.
 */
class PhoneDnd(private val context: Context, private val choices: AppChoices, private val scope: CoroutineScope) : DndSync.Device {
    private val manager = context.getSystemService(NotificationManager::class.java)

    /** What [DndSync] remembers between runs: not a setting, so not beside the user's choices. */
    private val prefs = context.getSharedPreferences("dnd", Context.MODE_PRIVATE)
    private val sync = DndSync(this, remoteWinsTies = false)
    private val _access = MutableStateFlow(manager.isNotificationPolicyAccessGranted)

    /** The app may read and set Do Not Disturb: Android gives it to an app with notification access, and on its own page. */
    val access: StateFlow<Boolean> = _access.asStateFlow()

    // Guarded by this object
    private var session: (suspend (Message) -> Unit)? = null
    private var together = false

    /** What [sync] sends with while the state is shared, null while it isn't. */
    private var shared: ((DndState) -> Unit)? = null

    /** What goes to the watch, in order, sent by one coroutine: [DndSync] doesn't wait for the link. */
    private val outbox = Channel<Pair<suspend (Message) -> Unit, DndState>>(Channel.UNLIMITED)

    init {
        val receiver = object : BroadcastReceiver() {
            override fun onReceive(c: Context, intent: Intent) {
                when (intent.action) {
                    NotificationManager.ACTION_INTERRUPTION_FILTER_CHANGED -> sync.onLocalChanged()
                    NotificationManager.ACTION_NOTIFICATION_POLICY_ACCESS_GRANTED_CHANGED -> refreshAccess()
                }
            }
        }
        val filter = IntentFilter(NotificationManager.ACTION_INTERRUPTION_FILTER_CHANGED).apply { addAction(NotificationManager.ACTION_NOTIFICATION_POLICY_ACCESS_GRANTED_CHANGED) }
        ContextCompat.registerReceiver(context, receiver, filter, ContextCompat.RECEIVER_EXPORTED)
        // What changed while the process wasn't there
        sync.onLocalChanged()
        scope.launch {
            for ((send, state) in outbox) {
                try {
                    send(state)
                } catch (_: IOException) {
                    // The session is ending; the next one starts with the state again
                } catch (_: CryptoFailure) {
                    // Closed meanwhile
                }
            }
        }
        scope.launch {
            choices.state.filterNotNull().map { it.dndTogether }.distinctUntilChanged().collect { on ->
                synchronized(this@PhoneDnd) { together = on }
                update()
            }
        }
    }

    /** Read again: the page came back from the system's access page, or the system said it changed. */
    fun refreshAccess() {
        _access.value = manager.isNotificationPolicyAccessGranted
        update()
    }

    /** A session with the notification service is up (the watch said whether it wants notifications). */
    fun onSession(send: suspend (Message) -> Unit) {
        synchronized(this) {
            if (session === send) return
            session = send
        }
        update()
    }

    fun onSessionEnded(send: suspend (Message) -> Unit) {
        synchronized(this) { if (session === send) session = null }
        update()
    }

    /** The watch's state: taken only while shared. */
    fun onRemote(state: DndState) = sync.onRemote(state)

    /** Shares with the session while the switch is on and the access is there; stops otherwise. */
    @Synchronized
    private fun update() {
        val send = session?.takeIf { together && _access.value }
        if (send === sharedSession) return
        // The session before, or the sharing with this one, ends first
        shared?.let(sync::onSessionDown)
        sharedSession = send
        shared = send?.let { to ->
            val out: (DndState) -> Unit = { state -> outbox.trySend(to to state) }
            out
        }
        shared?.let(sync::onSessionUp)
    }

    /** The session [shared] sends to. */
    private var sharedSession: (suspend (Message) -> Unit)? = null

    // ---- The phone's Do Not Disturb, for DndSync ----

    override fun current(): Boolean? = when (manager.currentInterruptionFilter) {
        NotificationManager.INTERRUPTION_FILTER_UNKNOWN -> null
        NotificationManager.INTERRUPTION_FILTER_ALL -> false
        else -> true
    }

    override fun set(on: Boolean) {
        try {
            manager.setInterruptionFilter(if (on) NotificationManager.INTERRUPTION_FILTER_PRIORITY else NotificationManager.INTERRUPTION_FILTER_ALL)
        } catch (e: SecurityException) {
            Log.w(TAG, "Do Not Disturb not set: no access")
            // Not from here: this runs inside [sync], and what follows the access takes this object's lock first (review)
            scope.launch { refreshAccess() }
        }
    }

    override var last: Boolean?
        get() = if (prefs.contains(LAST)) prefs.getBoolean(LAST, false) else null
        set(value) = prefs.edit { if (value == null) remove(LAST) else putBoolean(LAST, value) }

    override var changedAt: Long
        get() = prefs.getLong(CHANGED_AT, 0)
        set(value) = prefs.edit { putLong(CHANGED_AT, value) }

    override fun now() = System.currentTimeMillis()

    private companion object {
        const val TAG = "PhoneDnd"
        const val LAST = "last"
        const val CHANGED_AT = "changed_at"
    }
}
