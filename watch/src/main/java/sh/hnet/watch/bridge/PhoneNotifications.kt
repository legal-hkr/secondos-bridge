package sh.hnet.watch.bridge

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Person
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.graphics.BitmapFactory
import android.graphics.drawable.Icon
import android.net.Uri
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import sh.hnet.secondos.protocol.wire.DismissNotification
import sh.hnet.secondos.protocol.wire.IconData
import sh.hnet.secondos.protocol.wire.IconRequest
import sh.hnet.secondos.protocol.wire.Message
import sh.hnet.secondos.protocol.wire.NotificationLimits
import sh.hnet.secondos.protocol.wire.NotificationsWanted
import sh.hnet.secondos.protocol.wire.PhoneNotification
import java.io.File
import java.security.MessageDigest

/**
 * The phone's notifications on the watch (LOGIKA-3 §5): each one a notification of the bridge's own, under the phone
 * app's name (`android.substName`, with `SUBSTITUTE_NOTIFICATION_APP_NAME`) and icon, grouped by app, in a channel for each
 * importance. The phone owns the set: what it posts, removes or leaves out of its list is followed here,
 * and only while its session is up. Dismissed on the watch, the phone is told – at once, or when the link is back.
 *
 * Android allows a package 25 notifications: the watch shows the phone's newest [NotificationLimits.SHOWN].
 */
class PhoneNotifications(private val context: Context, private val store: PhoneStore) {
    private val manager = context.getSystemService(NotificationManager::class.java)
    private val icons = File(context.filesDir, "icons")
    private val handler = Handler(Looper.getMainLooper())

    /** What is posted: the notification, and whether it went up with its icon. */
    private class Shown(val notification: PhoneNotification, val withIcon: Boolean)

    // Everything below is guarded by this object: the session's thread, the main thread (dismissals, icons) and Settings' binder threads
    private val shown = HashMap<String, Shown>()
    private val asked = HashSet<String>()
    private val channels = HashSet<String>()
    private var send: ((Message) -> Unit)? = null
    private var nextRepost = 0L

    init {
        // A new process knows nothing of what the last one posted; the phone sends its set again with the session (review)
        manager.cancelAll()
    }

    /**
     * A session with the notification service is up: what was dismissed without the link first, then the switch.
     * [send] must not block: it is called under this object's lock, from the main thread too.
     */
    @Synchronized
    fun onSessionUp(send: (Message) -> Unit) {
        this.send = send
        asked.clear()
        val now = System.currentTimeMillis()
        // Too old only: the watch's clock may have been set back since (the phone sets it)
        store.pendingDismissals.filterValues { now - it.first <= DISMISSAL_KEPT_MS }.forEach { (key, times) -> send(DismissNotification(key, times.second)) }
        store.pendingDismissals = emptyMap()
        val wanted = store.notificationsFromPhone
        send(NotificationsWanted(wanted))
        if (!wanted) removeAll()
    }

    /** The session ended. The notifications stay: the launcher marks the phone as not connected. */
    @Synchronized
    fun onSessionDown(send: (Message) -> Unit) {
        if (this.send === send) this.send = null
    }

    /** A message handed to a session that never left the watch: a dismissal waits for the next one. */
    @Synchronized
    fun onNotDelivered(message: Message) {
        if (message is DismissNotification && store.phoneKey != null) keep(message)
    }

    /** The switch "Powiadomienia z telefonu" changed. */
    @Synchronized
    fun onWantedChanged() {
        val wanted = store.notificationsFromPhone
        send?.invoke(NotificationsWanted(wanted))
        if (!wanted) removeAll()
    }

    /** The phone's whole set: what isn't in it is gone. */
    @Synchronized
    fun onSet(keys: List<String>) {
        if (send == null) return
        val kept = keys.toSet()
        shown.keys.filter { it !in kept }.forEach(::remove)
    }

    /** [silent]: not news (the set sent again, or an older one that has room now): shown without alerting. */
    @Synchronized
    fun onPosted(notification: PhoneNotification, silent: Boolean) {
        // Only from the session that is up: a phone being forgotten may still be talking (review)
        if (send == null || !store.notificationsFromPhone) return
        val known = shown[notification.key]
        if (known == null && shown.size >= NotificationLimits.SHOWN) {
            // Full: the oldest gives way, unless the newcomer is older still
            val oldest = shown.values.minBy { it.notification.postTime }.notification
            if (oldest.postTime >= notification.postTime) return
            remove(oldest.key)
        }
        // The same again (the set at the start of a session): nothing to post, and Android counts every post against the bridge
        if (known != null && known.notification == notification && known.withIcon == hasIcon(notification.iconHash)) return
        post(notification, silent)
    }

    @Synchronized
    fun onRemoved(key: String) {
        if (send != null) remove(key)
    }

    /** An icon asked for: kept, and the notifications waiting for it shown again with it. */
    @Synchronized
    fun onIcon(icon: IconData) {
        if (send == null || icon.hash !in asked || icon.png.size > MAX_ICON_BYTES || !icon.hash.matches(HASH) || sha256(icon.png) != icon.hash) return
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(icon.png, 0, icon.png.size, bounds)
        if (bounds.outWidth !in 1..MAX_ICON_PX || bounds.outHeight !in 1..MAX_ICON_PX) return
        try {
            icons.mkdirs()
            File(icons, icon.hash).writeBytes(icon.png)
        } catch (e: java.io.IOException) {
            Log.w(TAG, "Icon not kept: ${e.javaClass.simpleName}")
            return
        }
        asked.remove(icon.hash)
        // One at a time, spaced: Android drops updates of a package that come faster than five a second
        shown.values.filter { it.notification.iconHash == icon.hash && !it.withIcon }.forEach { waiting ->
            val key = waiting.notification.key
            val at = maxOf(SystemClock.uptimeMillis(), nextRepost)
            nextRepost = at + REPOST_INTERVAL_MS
            handler.postAtTime({ repost(key) }, at)
        }
    }

    @Synchronized
    private fun repost(key: String) {
        val waiting = shown[key] ?: return
        if (!waiting.withIcon) post(waiting.notification, silent = true)
    }

    /** Dismissed on the watch (the notification's delete intent): the phone cancels its own. */
    @Synchronized
    fun onDismissed(key: String) {
        val dismissed = shown.remove(key)?.notification ?: return
        val message = DismissNotification(key, dismissed.postTime)
        val send = send
        if (send != null) send(message) else keep(message)
    }

    private fun keep(dismissal: DismissNotification) {
        store.pendingDismissals = store.pendingDismissals + (dismissal.key to (System.currentTimeMillis() to dismissal.postTime))
    }

    /** The phone is forgotten: its notifications go with it, and nothing waits for it. */
    @Synchronized
    fun onForgotten() {
        send = null
        removeAll()
        // Whatever this object lost track of, too
        manager.cancelAll()
        store.pendingDismissals = emptyMap()
        icons.listFiles()?.forEach { it.delete() }
    }

    private fun removeAll() = shown.keys.toList().forEach(::remove)

    private fun remove(key: String) {
        shown.remove(key)
        // Canceled by its own app: no delete intent, so the phone isn't asked to dismiss what it removed itself
        manager.cancel(key, ID)
    }

    /** Posts [n]; one that Android refuses is left out, the others and the session go on (review). */
    private fun post(n: PhoneNotification, silent: Boolean) {
        try {
            val icon = icon(n.iconHash)
            manager.notify(n.key, ID, build(n, icon, silent || (n.alertOnce && n.key in shown)))
            shown[n.key] = Shown(n, withIcon = icon != null)
        } catch (e: RuntimeException) {
            // The class only: a message could quote the notification
            Log.w(TAG, "Not shown: ${e.javaClass.simpleName}")
        }
    }

    /** [quiet]: no sound or vibration for this post. */
    private fun build(n: PhoneNotification, icon: Icon?, quiet: Boolean): Notification {
        val channel = channel(n)
        val extras = Bundle().apply {
            putString(EXTRA_SUBSTITUTE_APP_NAME, n.appName)
            // For the launcher: which icon this is, without comparing pictures
            if (icon != null) putString(EXTRA_ICON_HASH, n.iconHash)
        }
        val builder = Notification.Builder(context, channel)
            .setSmallIcon(icon ?: Icon.createWithResource(context, R.drawable.ic_mobile))
            .setContentTitle(n.title)
            .setContentText(n.text)
            .setSubText(n.subText)
            .setWhen(n.time)
            .setShowWhen(true)
            .setCategory(n.category)
            .setGroup(n.packageName)
            .setSortKey(n.sortKey)
            .setVisibility(n.visibility.coerceIn(Notification.VISIBILITY_SECRET, Notification.VISIBILITY_PUBLIC))
            .addExtras(extras)
            .setDeleteIntent(dismissal(n.key))
        if (quiet) {
            // Android 11 has no "silent" for one post: a group's child that leaves the alert to its summary makes none,
            // the first time too (`NotificationManagerService.shouldMuteNotificationLocked`); and its changes none either
            builder.setGroupAlertBehavior(Notification.GROUP_ALERT_SUMMARY).setOnlyAlertOnce(true)
        }
        if (n.messages.isNotEmpty()) {
            val style = Notification.MessagingStyle(Person.Builder().setName(context.getString(R.string.you)).build())
                .setConversationTitle(n.conversationTitle)
                .setGroupConversation(n.groupConversation)
            n.messages.forEach { m -> style.addMessage(m.text, m.time, m.sender?.takeIf { it.isNotBlank() }?.let { Person.Builder().setName(it).build() }) }
            builder.style = style
        } else if (n.bigText != null) {
            builder.style = Notification.BigTextStyle().bigText(n.bigText)
        }
        if (n.publicTitle != null || n.publicText != null) {
            builder.setPublicVersion(
                Notification.Builder(context, channel)
                    .setSmallIcon(Icon.createWithResource(context, R.drawable.ic_mobile))
                    .setContentTitle(n.publicTitle)
                    .setContentText(n.publicText)
                    .build(),
            )
        }
        val notification = builder.build()
        // The phone can't cancel it for the watch: the watch doesn't offer to
        if (!n.dismissable) notification.flags = notification.flags or Notification.FLAG_NO_CLEAR
        return notification
    }

    /**
     * The channel for the importance the notification has on the phone: the watch has no switches by phone app (D69,
     * the phone chooses the apps). A watch alerts by vibrating: no sound, and vibration where Android alerts at all.
     */
    private fun channel(n: PhoneNotification): String {
        val importance = n.importance.coerceIn(NotificationManager.IMPORTANCE_MIN, NotificationManager.IMPORTANCE_HIGH)
        val id = "$CHANNEL_PREFIX$importance"
        if (channels.add(id)) {
            val name = context.getString(
                when (importance) {
                    NotificationManager.IMPORTANCE_HIGH -> R.string.channel_urgent
                    NotificationManager.IMPORTANCE_DEFAULT -> R.string.channel_default
                    NotificationManager.IMPORTANCE_LOW -> R.string.channel_silent
                    else -> R.string.channel_minimized
                },
            )
            manager.createNotificationChannel(
                NotificationChannel(id, name, importance).apply {
                    setSound(null, null)
                    enableVibration(importance >= NotificationManager.IMPORTANCE_DEFAULT)
                },
            )
        }
        return id
    }

    private fun hasIcon(hash: String?): Boolean = hash != null && hash.matches(HASH) && File(icons, hash).exists()

    /** The icon kept under [hash]; one the watch doesn't have is asked for, once a session. */
    private fun icon(hash: String?): Icon? {
        if (hash == null || !hash.matches(HASH)) return null
        val file = File(icons, hash)
        if (file.exists()) BitmapFactory.decodeFile(file.path)?.let { return Icon.createWithBitmap(it) }
        if (asked.add(hash)) send?.invoke(IconRequest(hash))
        return null
    }

    private fun dismissal(key: String): PendingIntent = PendingIntent.getBroadcast(
        context,
        0,
        Intent(context, DismissReceiver::class.java).setData(Uri.Builder().scheme(SCHEME).opaquePart(key).build()),
        PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
    )

    private fun sha256(bytes: ByteArray): String = MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }

    companion object {
        private const val TAG = "PhoneNotifications"

        /** A channel's id: this and the importance. */
        private const val CHANNEL_PREFIX = "phone."

        /** `Notification.EXTRA_SUBSTITUTE_APP_NAME` (system API): the name shown in place of the bridge's. */
        private const val EXTRA_SUBSTITUTE_APP_NAME = "android.substName"

        /** The small icon's hash, for the launcher (its `Notifications`). */
        private const val EXTRA_ICON_HASH = "sh.hnet.watch.bridge.icon"

        /** One id, the phone's key as the tag. */
        private const val ID = 1

        /** A dismissal made without the link is sent once it is back, if no older than this. */
        private const val DISMISSAL_KEPT_MS = 24 * 60 * 60_000L
        private const val REPOST_INTERVAL_MS = 300L
        private const val MAX_ICON_BYTES = 32 * 1024
        private const val MAX_ICON_PX = NotificationLimits.ICON_PX * 2
        private val HASH = Regex("[0-9a-f]{64}")
        const val SCHEME = "phone-notification"
    }
}

/** A phone notification dismissed on the watch (its delete intent; not exported). */
class DismissReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val key = intent.data?.takeIf { it.scheme == PhoneNotifications.SCHEME }?.schemeSpecificPart ?: return
        (context.applicationContext as? BridgeApplication)?.bridge?.notifications?.onDismissed(key)
    }
}
