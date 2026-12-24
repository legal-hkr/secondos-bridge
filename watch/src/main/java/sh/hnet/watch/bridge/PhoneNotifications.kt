package sh.hnet.watch.bridge

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Person
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.drawable.Icon
import android.net.Uri
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import sh.hnet.secondos.protocol.wire.BlobAssembler
import sh.hnet.secondos.protocol.wire.DismissNotification
import sh.hnet.secondos.protocol.wire.IconData
import sh.hnet.secondos.protocol.wire.IconRequest
import sh.hnet.secondos.protocol.wire.Message
import sh.hnet.secondos.protocol.wire.NotificationLimits
import sh.hnet.secondos.protocol.wire.NotificationsWanted
import sh.hnet.secondos.protocol.wire.PhoneNotification
import android.app.RemoteInput
import android.os.Build
import sh.hnet.secondos.protocol.wire.ActionOutcome
import sh.hnet.secondos.protocol.wire.ActionResult
import sh.hnet.secondos.protocol.wire.PhoneAction
import sh.hnet.secondos.protocol.wire.RunAction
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
class PhoneNotifications(private val context: Context, private val store: PhoneStore, private val blobs: PhoneBlobs) {
    private val manager = context.getSystemService(NotificationManager::class.java)
    private val icons = File(context.filesDir, "icons")
    private val handler = Handler(Looper.getMainLooper())

    /** What is posted: the notification, whether it went up with its icon, and which of its pictures it went up with. */
    private class Shown(val notification: PhoneNotification, val withIcon: Boolean, val pictures: Set<String>)

    // Everything below is guarded by this object: the session's thread, the main thread (dismissals, icons) and Settings' binder threads
    private val shown = HashMap<String, Shown>()
    private val asked = HashSet<String>()
    private val channels = HashSet<String>()
    private var send: ((Message) -> Unit)? = null

    /**
     * How fast the bridge posts, counted as Android counts it (`RateEstimator`: the time between posts, smoothed):
     * Android drops, without a word, an update from a package that posts faster than five a second – and a session
     * starts with a burst (review: the pictures' reposts right after it were lost).
     */
    private var postInterval = 1000.0
    private var lastPost = 0L

    /** The actions sent to the phone, waiting for its answer: each holds its broadcast open for the launcher's result. */
    private val running = HashMap<Int, BroadcastReceiver.PendingResult>()
    private var lastAction = 0

    /** The phone's quick replies, as it last sent them; the launcher asks for them ([LinkContract.QUICK_REPLIES]). */
    @Volatile var quickReplies: List<String> = emptyList()
        private set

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
        if (this.send !== send) return
        this.send = null
        // No answer will come
        running.keys.toList().forEach { finish(it, LinkContract.ACTION_FAILED) }
    }

    /** A message handed to a session that never left the watch: a dismissal waits for the next one. */
    @Synchronized
    fun onNotDelivered(message: Message) {
        if (message is DismissNotification && store.phoneKey != null) keep(message)
        if (message is RunAction) finish(message.id, LinkContract.ACTION_FAILED)
    }

    // ---- Actions and replies (LOGIKA-3 §5): run on the phone, the result handed back to who sent the intent ----

    /** The phone's quick replies, whole. */
    @Synchronized
    fun onQuickReplies(replies: List<String>) {
        if (send == null) return
        quickReplies = replies.take(NotificationLimits.QUICK_REPLIES).map { it.take(NotificationLimits.REPLY) }.filter { it.isNotBlank() }
    }

    /**
     * An action's intent was sent (the launcher's button): the phone is asked to run it, and [result] stays open until
     * it answers – the sender of the intent then gets one of [LinkContract]'s action results – or [ACTION_TIMEOUT_MS] pass.
     * "Failed" means no answer too: the phone may have run an action whose answer never came.
     */
    @Synchronized
    fun onAction(key: String, index: Int, title: String, text: String?, result: BroadcastReceiver.PendingResult) {
        val send = send
        // The action the intent was made for: a notification whose action at that place is another one by now has a
        // new intent, and the old one runs nothing (review)
        val action = shown[key]?.notification?.actions?.firstOrNull { it.index == index && it.title == title }
        if (send == null || action == null) {
            result.resultCode = LinkContract.ACTION_FAILED
            result.finish()
            return
        }
        val id = ++lastAction
        running[id] = result
        send(RunAction(id, key, index, action.title, text?.take(NotificationLimits.REPLY)))
        handler.postDelayed({ synchronized(this) { finish(id, LinkContract.ACTION_FAILED) } }, ACTION_TIMEOUT_MS)
    }

    @Synchronized
    fun onActionResult(result: ActionResult) {
        finish(
            result.id,
            when (result.actionOutcome) {
                ActionOutcome.DONE -> LinkContract.ACTION_DONE
                ActionOutcome.OPEN_ON_PHONE -> LinkContract.ACTION_OPEN_ON_PHONE
                ActionOutcome.GONE, ActionOutcome.FAILED -> LinkContract.ACTION_FAILED
            },
        )
    }

    /** Ends the broadcast of the action [id] with [code]; nothing for one that ended already. */
    private fun finish(id: Int, code: Int) {
        val result = running.remove(id) ?: return
        result.resultCode = code
        result.finish()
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
    fun onPosted(posted: PhoneNotification, silent: Boolean) {
        // Only from the session that is up: a phone being forgotten may still be talking (review)
        if (send == null || !store.notificationsFromPhone || posted.key.length > NotificationLimits.KEY) return
        val notification = limited(posted)
        val known = shown[notification.key]
        if (known == null && shown.size >= NotificationLimits.SHOWN) {
            // Full: the oldest gives way, unless the newcomer is older still
            val oldest = shown.values.minBy { it.notification.postTime }.notification
            if (oldest.postTime >= notification.postTime) return
            remove(oldest.key)
        }
        // The same again (the set at the start of a session): nothing to post, and Android counts every post against the bridge
        if (known != null && known.notification == notification && known.withIcon == hasIcon(notification.iconHash) && known.pictures == kept(notification)) {
            // What it still lacks is asked for again: the link may have gone before it came (review)
            if (!known.withIcon) icon(notification.iconHash)
            pictures(notification).forEach { blobs.file(it) }
            return
        }
        post(notification, silent)
    }

    /** [n] within the limits the phone keeps to: a frame has room for far more, and every picture a shown notification names stays on the watch (review). */
    private fun limited(n: PhoneNotification) = n.copy(
        appName = n.appName.take(NotificationLimits.NAME),
        title = n.title?.take(NotificationLimits.TITLE),
        text = n.text?.take(NotificationLimits.TEXT),
        bigText = n.bigText?.take(NotificationLimits.BIG_TEXT),
        category = n.category?.take(NotificationLimits.NAME),
        group = n.group?.take(NotificationLimits.NAME),
        sortKey = n.sortKey?.take(NotificationLimits.NAME),
        publicTitle = n.publicTitle?.take(NotificationLimits.TITLE),
        publicText = n.publicText?.take(NotificationLimits.TEXT),
        conversationTitle = n.conversationTitle?.take(NotificationLimits.TITLE),
        subText = n.subText?.take(NotificationLimits.TITLE),
        messages = n.messages.takeLast(NotificationLimits.MESSAGES).map { it.copy(sender = it.sender?.take(NotificationLimits.NAME), text = it.text.take(NotificationLimits.MESSAGE_TEXT)) },
        actions = n.actions.take(NotificationLimits.ACTIONS).map { action ->
            action.copy(title = action.title.take(NotificationLimits.ACTION_TITLE), choices = action.choices.take(NotificationLimits.CHOICES).map { it.take(NotificationLimits.CHOICE) })
        },
    )

    @Synchronized
    fun onRemoved(key: String) {
        if (send != null) remove(key)
    }

    /** An icon asked for: kept, and the notifications waiting for it shown again with it. */
    @Synchronized
    fun onIcon(icon: IconData) {
        if (send == null || icon.hash !in asked || icon.png.size > MAX_ICON_BYTES || !BlobAssembler.isHash(icon.hash) || sha256(icon.png) != icon.hash) return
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
        onIconKept?.let { kept -> handler.post { kept(icon.hash) } }
        // One at a time, spaced: Android drops updates of a package that come faster than five a second
        shown.values.filter { it.notification.iconHash == icon.hash && !it.withIcon }.forEach { repostLater(it.notification.key) }
    }

    /** A picture asked for is there now ([PhoneBlobs]): the notifications waiting for it are shown again with it. */
    @Synchronized
    fun onBlob(hash: String) {
        if (send == null) return
        shown.values.filter { hash in pictures(it.notification) && hash !in it.pictures }.forEach { repostLater(it.notification.key) }
    }

    private fun repostLater(key: String) {
        handler.post { repost(key) }
    }

    /** Shown again, without alerting, if it has more to show than it went up with – when Android will take the update. */
    @Synchronized
    private fun repost(key: String) {
        val waiting = shown[key] ?: return
        if (waiting.withIcon == hasIcon(waiting.notification.iconHash) && waiting.pictures == kept(waiting.notification)) return
        // The smoothed time between posts, this one counted, must stay above the limit's
        val wait = lastPost + ((MIN_POST_INTERVAL - 0.8 * postInterval) / 0.2 * 1000).toLong() - SystemClock.elapsedRealtime()
        if (lastPost != 0L && wait > 0) {
            handler.postDelayed({ repost(key) }, wait)
            return
        }
        post(waiting.notification, silent = true)
    }

    /** A post went to Android: counted as Android counts it. */
    private fun counted() {
        val now = SystemClock.elapsedRealtime()
        if (lastPost != 0L) postInterval = 0.8 * postInterval + 0.2 * maxOf((now - lastPost) / 1000.0, 0.0005)
        lastPost = now
    }

    /** The pictures of what is shown stay on the watch ([PhoneBlobs.retain]). */
    private fun retain() = blobs.retain(OWNER, shown.values.flatMapTo(HashSet()) { pictures(it.notification) })

    /** The pictures [n] names: its own or its messages', and its avatar. */
    private fun pictures(n: PhoneNotification): List<String> = listOfNotNull(n.pictureHash, n.avatarHash) + n.messages.mapNotNull { it.pictureHash }

    /** Those of [n]'s pictures the watch has. */
    private fun kept(n: PhoneNotification): Set<String> = pictures(n).filterTo(HashSet()) { blobs.has(it) }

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
        running.keys.toList().forEach { finish(it, LinkContract.ACTION_FAILED) }
        quickReplies = emptyList()
    }

    private fun removeAll() = shown.keys.toList().forEach(::remove)

    private fun remove(key: String) {
        shown.remove(key)
        retain()
        // Canceled by its own app: no delete intent, so the phone isn't asked to dismiss what it removed itself
        manager.cancel(key, ID)
    }

    /** Posts [n]; one that Android refuses is left out, the others and the session go on (review). */
    private fun post(n: PhoneNotification, silent: Boolean) {
        try {
            val icon = icon(n.iconHash)
            // Those the watch has; the others are asked for and the notification shown again when they come
            val pictures = pictures(n).mapNotNull { hash -> blobs.file(hash)?.let { hash to it } }.toMap()
            manager.notify(n.key, ID, build(n, icon, pictures, silent || (n.alertOnce && n.key in shown)))
            counted()
            shown[n.key] = Shown(n, withIcon = icon != null, pictures = pictures.keys)
            retain()
        } catch (e: RuntimeException) {
            // The class only: a message could quote the notification
            Log.w(TAG, "Not shown: ${e.javaClass.simpleName}")
        }
    }

    /** [pictures]: those of the notification's pictures the watch has, by hash. [quiet]: no sound or vibration for this post. */
    private fun build(n: PhoneNotification, icon: Icon?, pictures: Map<String, File>, quiet: Boolean): Notification {
        val avatar = n.avatarHash?.let(pictures::get)?.let { BitmapFactory.decodeFile(it.path) }
        val picture = n.pictureHash?.let(pictures::get)?.let { BitmapFactory.decodeFile(it.path) }
        val channel = channel(n)
        val extras = Bundle().apply {
            putString(EXTRA_SUBSTITUTE_APP_NAME, n.appName)
            // For the launcher: which icon this is, without comparing pictures
            if (icon != null) putString(EXTRA_ICON_HASH, n.iconHash)
            if (avatar != null) putString(EXTRA_AVATAR_HASH, n.avatarHash)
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
        // Whose it is: the large icon, as on the phone
        if (avatar != null) builder.setLargeIcon(Icon.createWithBitmap(avatar))
        if (quiet) {
            // Android 11 has no "silent" for one post: a group's child that leaves the alert to its summary makes none,
            // the first time too (`NotificationManagerService.shouldMuteNotificationLocked`); and its changes none either
            builder.setGroupAlertBehavior(Notification.GROUP_ALERT_SUMMARY).setOnlyAlertOnce(true)
        }
        n.actions.forEach { action ->
            // No icon: the launcher shows an action by its words
            val built = Notification.Action.Builder(null, action.title, actionIntent(n.key, action))
            if (action.reply) {
                built.addRemoteInput(
                    RemoteInput.Builder(KEY_REPLY)
                        .setLabel(action.title)
                        .setChoices(action.choices.toTypedArray())
                        .setAllowFreeFormInput(action.freeForm)
                        .build(),
                )
            }
            builder.addAction(built.build())
        }
        if (n.messages.isNotEmpty()) {
            val style = Notification.MessagingStyle(Person.Builder().setName(context.getString(R.string.you)).build())
                .setConversationTitle(n.conversationTitle)
                .setGroupConversation(n.groupConversation)
            n.messages.forEach { m ->
                val message = Notification.MessagingStyle.Message(m.text, m.time, m.sender?.takeIf { it.isNotBlank() }?.let { Person.Builder().setName(it).build() })
                // Its picture by address, Android's way for a message: the launcher reads it from the bridge ([BlobProvider])
                m.pictureHash?.takeIf { it in pictures }?.let { message.setData(BlobProvider.TYPE, BlobProvider.uri(it)) }
                style.addMessage(message)
            }
            builder.style = style
        } else if (picture != null) {
            builder.style = Notification.BigPictureStyle().bigPicture(picture)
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

    private fun hasIcon(hash: String?): Boolean = hash != null && BlobAssembler.isHash(hash) && File(icons, hash).exists()

    /** A phone app's icon for another use than a notification (what is played): as [icon], a bitmap. */
    @Synchronized
    fun appIcon(hash: String?): Bitmap? {
        if (hash == null || !BlobAssembler.isHash(hash)) return null
        val file = File(icons, hash)
        if (file.exists()) BitmapFactory.decodeFile(file.path)?.let { return it }
        if (asked.add(hash)) send?.invoke(IconRequest(hash))
        return null
    }

    /** Told, off this object's lock, the hash of an icon just kept. */
    var onIconKept: ((String) -> Unit)? = null

    /** The icon kept under [hash]; one the watch doesn't have is asked for, once a session. */
    private fun icon(hash: String?): Icon? {
        if (hash == null || !BlobAssembler.isHash(hash)) return null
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

    /**
     * The intent of an action: to [ActionReceiver], one for each notification, action (its place and title) and kind.
     * A reply's takes the text the launcher fills in, so it can't be immutable.
     */
    private fun actionIntent(key: String, action: PhoneAction): PendingIntent {
        val data = Uri.Builder().scheme(ACTION_SCHEME).opaquePart(key)
            .fragment(action.index.toString() + (if (action.reply) REPLY_MARK else "") + TITLE_SEPARATOR + action.title)
            .build()
        val mutability = if (!action.reply) PendingIntent.FLAG_IMMUTABLE else if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) PendingIntent.FLAG_MUTABLE else 0
        return PendingIntent.getBroadcast(context, 0, Intent(context, ActionReceiver::class.java).setData(data), mutability or PendingIntent.FLAG_UPDATE_CURRENT)
    }

    private fun sha256(bytes: ByteArray): String = MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }

    companion object {
        private const val TAG = "PhoneNotifications"

        /** A channel's id: this and the importance. */
        private const val CHANNEL_PREFIX = "phone."

        /** `Notification.EXTRA_SUBSTITUTE_APP_NAME` (system API): the name shown in place of the bridge's. */
        private const val EXTRA_SUBSTITUTE_APP_NAME = "android.substName"

        /** The small icon's hash, for the launcher (its `Notifications`). */
        private const val EXTRA_ICON_HASH = "sh.hnet.watch.bridge.icon"

        /** The large icon's hash, for the launcher: which avatar this is, without comparing pictures. */
        private const val EXTRA_AVATAR_HASH = "sh.hnet.watch.bridge.avatar"

        /** One id, the phone's key as the tag. */
        private const val ID = 1

        /** A dismissal made without the link is sent once it is back, if no older than this. */
        private const val DISMISSAL_KEPT_MS = 24 * 60 * 60_000L
        private const val OWNER = "notifications"

        /** Seconds between posts, smoothed, below which no update is sent: Android's limit is five a second (0.2 s). */
        private const val MIN_POST_INTERVAL = 0.25
        private const val MAX_ICON_BYTES = 32 * 1024
        private const val MAX_ICON_PX = NotificationLimits.ICON_PX * 2
        const val SCHEME = "phone-notification"
        const val ACTION_SCHEME = "phone-action"

        /** After the action's index in the intent's data: the action takes a text. */
        const val REPLY_MARK = "r"

        /** Between the action's place and its title in the intent's data. */
        const val TITLE_SEPARATOR = "/"

        /** The reply's text in the intent (`RemoteInput`'s result key). */
        const val KEY_REPLY = "reply"

        /**
         * The launcher's button waits this long at most. Short: Android delivers ordered broadcasts one at a time, so
         * others on the watch wait behind an action that gets no answer (review).
         */
        private const val ACTION_TIMEOUT_MS = 5_000L
    }
}

/** A phone notification dismissed on the watch (its delete intent; not exported). */
class DismissReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val key = intent.data?.takeIf { it.scheme == PhoneNotifications.SCHEME }?.schemeSpecificPart ?: return
        (context.applicationContext as? BridgeApplication)?.bridge?.notifications?.onDismissed(key)
    }
}

/**
 * An action of a phone notification run on the watch (its intent; not exported): handed to the phone, the broadcast
 * kept open until the phone answers, so whoever sent the intent gets the result ([LinkContract.ACTION_DONE]…).
 */
class ActionReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val data = intent.data?.takeIf { it.scheme == PhoneNotifications.ACTION_SCHEME } ?: return
        val key = data.schemeSpecificPart ?: return
        val fragment = data.fragment ?: return
        val index = fragment.substringBefore(PhoneNotifications.TITLE_SEPARATOR).removeSuffix(PhoneNotifications.REPLY_MARK).toIntOrNull() ?: return
        val title = fragment.substringAfter(PhoneNotifications.TITLE_SEPARATOR, "")
        val text = RemoteInput.getResultsFromIntent(intent)?.getCharSequence(PhoneNotifications.KEY_REPLY)?.toString()
        val notifications = (context.applicationContext as? BridgeApplication)?.bridge?.notifications
        if (notifications == null) {
            resultCode = LinkContract.ACTION_FAILED
            return
        }
        notifications.onAction(key, index, title, text, goAsync())
    }
}
