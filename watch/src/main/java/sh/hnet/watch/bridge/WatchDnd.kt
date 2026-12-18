package sh.hnet.watch.bridge

import android.app.NotificationManager
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.util.Log
import androidx.core.content.ContextCompat
import sh.hnet.secondos.protocol.sync.DndSync

/**
 * The watch's Do Not Disturb for [DndSync] (LOGIKA-3 §7): on is any filter but "all"; set as the watch's own switch
 * sets it (priority only, or all), which the bridge may do with `MANAGE_NOTIFICATIONS`. Changes are followed from the
 * start of the process, with or without a phone: when the watch's state last changed must be known when one connects.
 */
class WatchDnd(private val context: Context, private val store: PhoneStore) : DndSync.Device {
    private val manager = context.getSystemService(NotificationManager::class.java)
    val sync = DndSync(this, remoteWinsTies = true)

    fun start() {
        val receiver = object : BroadcastReceiver() {
            override fun onReceive(c: Context, intent: Intent) = sync.onLocalChanged()
        }
        ContextCompat.registerReceiver(context, receiver, IntentFilter(NotificationManager.ACTION_INTERRUPTION_FILTER_CHANGED), ContextCompat.RECEIVER_EXPORTED)
        // What changed while the process wasn't there
        sync.onLocalChanged()
    }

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
        }
    }

    override var last: Boolean?
        get() = store.dndLast
        set(value) {
            store.dndLast = value
        }

    override var changedAt: Long
        get() = store.dndChangedAt
        set(value) {
            store.dndChangedAt = value
        }

    override fun now() = System.currentTimeMillis()

    private companion object {
        const val TAG = "WatchDnd"
    }
}
