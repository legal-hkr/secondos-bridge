package sh.hnet.secondos.link

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import androidx.core.content.ContextCompat
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import sh.hnet.secondos.R

/**
 * Says in a notification that the watch isn't connected (owner, 20 Dec 2026; LOGIKA-6, D103): whoever relies on the
 * watch for their notifications must be able to see, on the phone, that it gets none. Shown once the phone has
 * settled on not being connected – the watch wasn't found by the attempt that follows a drop (the Bluetooth stack's
 * own half minute at most), Bluetooth is off, something needs seeing to –, so a link that mends itself says nothing.
 * An ordinary notification without a sound (owner, 20 Dec 2026: the link comes back by itself, so it needn't stay
 * against the user's will): said once for each thing there is to say while the link is away – swiped away, it stays
 * away –, and gone by itself when the link is back. Without a watch there is nothing to say.
 */
class LinkNotice(private val context: Context, private val state: StateFlow<LinkState>, scope: CoroutineScope) {
    private val manager = context.getSystemService(NotificationManager::class.java)

    /** What has been said since the link went: each thing once – swiped away, it stays away. Empty again once the link is back. */
    private val said = HashSet<String>()

    init {
        scope.launch { state.collect { show() } }
        // Notifications, or this kind of them, switched back on while there is no link: what there is to say is said
        // now, whatever was said before – it couldn't be shown then (review)
        val unblocked = object : BroadcastReceiver() {
            override fun onReceive(c: Context, intent: Intent) {
                if (intent.getBooleanExtra(NotificationManager.EXTRA_BLOCKED_STATE, true)) return
                if (intent.action == NotificationManager.ACTION_NOTIFICATION_CHANNEL_BLOCK_STATE_CHANGED && intent.getStringExtra(NotificationManager.EXTRA_NOTIFICATION_CHANNEL_ID) != CHANNEL) return
                show(again = true)
            }
        }
        val filter = IntentFilter(NotificationManager.ACTION_APP_BLOCK_STATE_CHANGED).apply { addAction(NotificationManager.ACTION_NOTIFICATION_CHANNEL_BLOCK_STATE_CHANGED) }
        ContextCompat.registerReceiver(context, unblocked, filter, ContextCompat.RECEIVER_NOT_EXPORTED)
    }

    /**
     * Brings the notification in line with the link's state as it is now – read here, under the lock, so that two
     * callers can't leave it as the older of them saw things (review). [again]: nothing counts as said yet.
     */
    @Synchronized
    private fun show(again: Boolean = false) {
        if (again) said.clear()
        val reason = when (val now = state.value) {
            LinkState.Connected, LinkState.NoWatch -> {
                said.clear()
                manager.cancel(ID)
                return
            }
            // An attempt under way: what is shown, if anything, stays until it ends one way or the other
            LinkState.Connecting -> return
            LinkState.Away -> context.getString(R.string.label_out_of_range)
            LinkState.BluetoothOff -> context.getString(R.string.title_bluetooth_off)
            LinkState.NoPermission -> context.getString(R.string.title_no_nearby_access)
            LinkState.Forgotten -> context.getString(R.string.title_watch_forgot)
            is LinkState.Mismatch -> context.getString(if (now.watchIsNewer) R.string.title_update_app else R.string.title_update_watch)
        }
        // Said before in this stretch without the link: only a notification that is still there is brought up to
        // date, when it says something else by now – one swiped away isn't shown a second time
        if (reason in said) {
            val shown = manager.activeNotifications.firstOrNull { it.id == ID } ?: return
            if (shown.notification.extras.getCharSequence(Notification.EXTRA_TEXT)?.toString() == reason) return
        }
        if (!manager.areNotificationsEnabled()) return
        said += reason
        // In with the other notifications, not folded away among the silent ones, and without a sound of its own
        val channel = NotificationChannel(CHANNEL, context.getString(R.string.channel_link), NotificationManager.IMPORTANCE_DEFAULT).apply {
            setSound(null, null)
            enableVibration(false)
        }
        manager.createNotificationChannel(channel)
        val open = context.packageManager.getLaunchIntentForPackage(context.packageName)?.let { PendingIntent.getActivity(context, 0, it, PendingIntent.FLAG_IMMUTABLE) }
        val notification = Notification.Builder(context, CHANNEL)
            .setSmallIcon(R.drawable.ic_watch_off)
            .setContentTitle(context.getString(R.string.label_watch_not_connected))
            .setContentText(reason)
            .setContentIntent(open)
            .setAutoCancel(true)
            .setOnlyAlertOnce(true)
            .setShowWhen(false)
            .setCategory(Notification.CATEGORY_STATUS)
            .setLocalOnly(true)
            .build()
        manager.notify(ID, notification)
    }

    private companion object {
        const val CHANNEL = "link"
        const val ID = 2
    }
}
