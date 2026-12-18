package sh.hnet.secondos.notifications

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import sh.hnet.secondos.R

/**
 * "Otwórz na telefonie" (D56 A): an action run on the watch that opens a screen of its app. A phone doesn't let an app
 * open a screen from the background, so the app shows a notification of its own that carries the action's intent: a
 * tap on it opens the screen, as a tap on the action would have. It goes by itself after [TIMEOUT_MS].
 */
class OpenOnPhone(private val context: Context) {
    private val manager = context.getSystemService(NotificationManager::class.java)

    /** False when the app may not post notifications (the watch role grants it; the user can take it away), or the user switched this kind off. */
    fun show(key: String, intent: PendingIntent, action: String, appName: String): Boolean {
        if (!manager.areNotificationsEnabled()) return false
        manager.createNotificationChannel(NotificationChannel(CHANNEL, context.getString(R.string.channel_open_on_phone), NotificationManager.IMPORTANCE_HIGH))
        if (manager.getNotificationChannel(CHANNEL)?.importance == NotificationManager.IMPORTANCE_NONE) return false
        val notification = Notification.Builder(context, CHANNEL)
            .setSmallIcon(R.drawable.ic_notification)
            .setContentTitle(action)
            .setContentText(appName)
            .setContentIntent(intent)
            .setAutoCancel(true)
            .setTimeoutAfter(TIMEOUT_MS)
            .setLocalOnly(true)
            .build()
        // One for each notification acted on: asked again, it alerts again
        manager.notify(key, ID, notification)
        return true
    }

    private companion object {
        const val CHANNEL = "open_on_phone"
        const val ID = 1
        const val TIMEOUT_MS = 2 * 60_000L
    }
}
