package sh.hnet.secondos.notifications

import android.app.Notification
import android.app.NotificationManager
import android.content.Context
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.os.Process
import android.service.notification.NotificationListenerService
import android.service.notification.NotificationListenerService.RankingMap
import android.service.notification.StatusBarNotification
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.graphics.drawable.toBitmap
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import sh.hnet.secondos.protocol.crypto.CryptoFailure
import sh.hnet.secondos.protocol.wire.IconData
import sh.hnet.secondos.protocol.wire.Message
import sh.hnet.secondos.protocol.wire.NotificationLimits
import sh.hnet.secondos.protocol.wire.NotificationPosted
import sh.hnet.secondos.protocol.wire.NotificationRemoved
import sh.hnet.secondos.protocol.wire.NotificationSet
import sh.hnet.secondos.protocol.wire.PhoneMessage
import sh.hnet.secondos.protocol.wire.PhoneNotification
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.security.MessageDigest

/**
 * The phone's notifications for the watch (LOGIKA-3 §4): what the notification listener sees, less what never goes
 * (ongoing ones, those marked local only, group summaries, this app's own, another profile's, suspended or switched-off
 * apps), kept as the set the watch should have. While a session wants them the watch gets the newest
 * [NotificationLimits.SHOWN]: all of them without alerting when the session starts – so a removal missed without the
 * link repairs itself –, then every change.
 *
 * One event at a time, in order ([events]): the listener's callbacks, the session's messages and the delayed sends all
 * pass through it. Nothing of a notification's content is logged or kept on disk.
 */
class NotificationRelay(private val context: Context, private val choices: AppChoices, private val scope: CoroutineScope) {
    private val events = Channel<suspend () -> Unit>(Channel.UNLIMITED)

    // Everything below belongs to the events' coroutine
    private var listener: NotificationListenerService? = null

    /** Every notification that may go to the watch, by key. */
    private val current = HashMap<String, PhoneNotification>()

    /** The keys the watch has been sent in this session. */
    private val onWatch = HashSet<String>()
    private var send: (suspend (Message) -> Unit)? = null
    private val lastSent = HashMap<String, Long>()
    private val delayed = HashMap<String, Job>()
    private val icons = HashMap<String, Pair<String, ByteArray>>()

    init {
        scope.launch {
            // The user's choices first: before they are read nothing is known to be allowed (review: a listener bound at
            // the process's start saw every app as switched off, and the watch was sent an empty set)
            choices.state.first { it != null }
            for (event in events) {
                try {
                    event()
                } catch (e: CancellationException) {
                    throw e
                } catch (_: IOException) {
                    // The session is ending; its reader notices
                } catch (_: CryptoFailure) {
                    // Closed meanwhile (its cipher destroyed)
                } catch (e: RuntimeException) {
                    // A notification this code can't read must not stop the others. The class only: a message could quote content
                    Log.w(TAG, "Notification event failed: ${e.javaClass.simpleName}")
                }
            }
        }
    }

    private fun post(event: suspend () -> Unit) {
        events.trySend(event)
    }

    // ---- The listener ----

    fun onListenerConnected(service: NotificationListenerService) = post {
        listener = service
        reload(service)
        sendAll()
    }

    fun onListenerDisconnected(service: NotificationListenerService) = post {
        if (listener === service) listener = null
    }

    fun onPosted(sbn: StatusBarNotification) = post {
        val service = listener ?: return@post
        if (eligible(sbn)) choices.posted(sbn.packageName, sbn.postTime)
        val notification = convert(service, sbn)
        if (notification == null) {
            // Became something that doesn't go (ongoing, a summary): gone from the watch, if it was there
            remove(sbn.key)
            return@post
        }
        val known = current[notification.key]
        if (known == notification) return@post
        current[notification.key] = notification
        if (notification.key in onWatch) sendPaced(notification.key) else reconcile(news = notification.key)
    }

    fun onRemoved(sbn: StatusBarNotification) = post { remove(sbn.key) }

    /** The ranking changed (importance, an app suspended, the lock screen's visibility): what goes is worked out again. */
    fun onRankingChanged() = post {
        val service = listener ?: return@post
        val before = HashMap(current)
        reload(service)
        (before.keys - current.keys).forEach { key -> if (onWatch.remove(key)) trySend(NotificationRemoved(key)) }
        current.forEach { (key, notification) -> if (key in onWatch && before[key] != notification) sendPaced(key) }
        reconcile(news = null)
    }

    /** [current] from what the listener has now. */
    private fun reload(service: NotificationListenerService) {
        val active = try {
            service.activeNotifications.orEmpty()
        } catch (e: SecurityException) {
            emptyArray()
        }
        // Built beside the old one: a switched-off app's notification that the watch has already stays as it was
        val next = HashMap<String, PhoneNotification>()
        active.forEach { sbn -> convert(service, sbn)?.let { next[it.key] = it } }
        current.clear()
        current.putAll(next)
    }

    // ---- The session ----

    /** The watch's switch, at the start of a session and when it changes. */
    fun onWanted(wanted: Boolean, send: suspend (Message) -> Unit) = post {
        this.send = if (wanted) send else null
        if (wanted) sendAll()
    }

    fun onSessionEnded(send: suspend (Message) -> Unit) = post {
        if (this.send === send) this.send = null
    }

    /**
     * Dismissed on the watch: canceled here, unless the phone has posted a newer one under that key since (a dismissal
     * made without the link arrives late; review). Gone from the set at once – Android cancels a moment later, and the
     * watch must not get it back meanwhile. Only what the watch could have: a key the phone never sent is ignored.
     */
    fun onDismissed(key: String, postTime: Long) = post {
        val known = current[key] ?: return@post
        if (known.postTime > postTime) return@post
        remove(key)
        try {
            listener?.cancelNotification(key)
        } catch (e: SecurityException) {
            Log.w(TAG, "Not dismissed: no access")
        }
    }

    fun onIconRequested(hash: String, send: suspend (Message) -> Unit) = post {
        icons.values.firstOrNull { it.first == hash }?.let { send(IconData(hash, it.second)) }
    }

    // ---- Sending ----

    /** The newest [NotificationLimits.SHOWN]: what the watch has room for. */
    private fun window(): List<PhoneNotification> = current.values.sortedByDescending { it.postTime }.take(NotificationLimits.SHOWN)

    /** A session starts, or everything changed: the whole set, without alerting. */
    private suspend fun sendAll() {
        if (send == null) return
        delayed.values.forEach { it.cancel() }
        delayed.clear()
        lastSent.clear()
        onWatch.clear()
        val window = window()
        trySend(NotificationSet(window.map { it.key }))
        window.forEach { sendNow(it.key, silent = true) }
    }

    /**
     * After a change of the set: what fell out of the newest goes from the watch, what came into them is sent –
     * alerting only for [news], the notification just posted; an older one that has room now arrives quietly.
     */
    private suspend fun reconcile(news: String?) {
        if (send == null) return
        val window = window()
        val keys = window.mapTo(HashSet()) { it.key }
        onWatch.filter { it !in keys }.forEach { key ->
            onWatch.remove(key)
            trySend(NotificationRemoved(key))
        }
        window.forEach { if (it.key !in onWatch) sendNow(it.key, silent = it.key != news) }
    }

    private suspend fun sendNow(key: String, silent: Boolean = false) {
        val notification = current[key] ?: return
        lastSent[key] = System.currentTimeMillis()
        if (trySend(NotificationPosted(notification, silent))) onWatch += key
    }

    /**
     * A change of a notification the watch has: at most one every [UPDATE_INTERVAL_MS] a notification, the last
     * state winning (a download's progress): Android on the watch drops updates that come too fast.
     */
    private suspend fun sendPaced(key: String) {
        val wait = UPDATE_INTERVAL_MS - (System.currentTimeMillis() - (lastSent[key] ?: 0))
        if (wait <= 0) {
            sendNow(key)
        } else if (delayed[key]?.isActive != true) {
            delayed[key] = scope.launch {
                delay(wait)
                post {
                    delayed.remove(key)
                    if (key in onWatch) sendNow(key)
                }
            }
        }
    }

    private suspend fun remove(key: String) {
        delayed.remove(key)?.cancel()
        lastSent.remove(key)
        if (current.remove(key) == null) return
        if (onWatch.remove(key)) trySend(NotificationRemoved(key))
        // Room for an older one
        reconcile(news = null)
    }

    /**
     * Sends [message] if a session wants it; false when it didn't go. A message too large for a frame is that one
     * message's failure, not the session's: the others still go (review).
     */
    private suspend fun trySend(message: Message): Boolean {
        val send = send ?: return false
        return try {
            send(message)
            true
        } catch (e: IllegalArgumentException) {
            Log.w(TAG, "Not sent: too large")
            false
        }
    }

    // ---- From Android's notification to the watch's ----

    /** What never goes, whatever the user chose: this app's own, ongoing ones, local-only ones, group summaries, another profile's, a key too long to send. */
    private fun eligible(sbn: StatusBarNotification): Boolean {
        val n = sbn.notification
        // Clearable only: neither ongoing nor one the user can't dismiss, such as a paused player's (D42, D68)
        return sbn.packageName != context.packageName && sbn.isClearable &&
            n.flags and (Notification.FLAG_LOCAL_ONLY or Notification.FLAG_GROUP_SUMMARY) == 0 &&
            // A profile's apps aren't on the page's list, so they couldn't be switched off: only the user's own go
            sbn.user == Process.myUserHandle() &&
            sbn.key.length <= NotificationLimits.KEY
    }

    /** The notification as the watch gets it, or null for one that doesn't go. */
    private fun convert(service: NotificationListenerService, sbn: StatusBarNotification): PhoneNotification? {
        if (!eligible(sbn)) return null
        val n = sbn.notification
        // The switch decides from the moment it moves: what the watch has already stays until the phone removes it (SPEC §7)
        if (choices.state.value?.enabled(sbn.packageName) != true) return current[sbn.key]
        val ranking = NotificationListenerService.Ranking()
        val ranked = try {
            service.currentRanking.getRanking(sbn.key, ranking)
        } catch (e: SecurityException) {
            false
        }
        if (ranked && (ranking.importance == NotificationManager.IMPORTANCE_NONE || ranking.isSuspended)) return null
        val extras = n.extras
        val style = NotificationCompat.MessagingStyle.extractMessagingStyleFromNotification(n)
        val public = n.publicVersion?.extras
        // The user's choice for the phone's lock screen (per app or channel) before the app's own: a locked watch shows no more
        val visibility = ranking.lockscreenVisibilityOverride.takeIf { ranked && it != NotificationListenerService.Ranking.VISIBILITY_NO_OVERRIDE } ?: n.visibility
        return PhoneNotification(
            key = sbn.key,
            packageName = sbn.packageName,
            appName = appName(sbn.packageName).take(NotificationLimits.NAME),
            iconHash = icon(sbn.packageName)?.first,
            title = extras.getCharSequence(Notification.EXTRA_TITLE)?.toString()?.take(NotificationLimits.TITLE),
            text = extras.getCharSequence(Notification.EXTRA_TEXT)?.toString()?.take(NotificationLimits.TEXT),
            bigText = extras.getCharSequence(Notification.EXTRA_BIG_TEXT)?.toString()?.take(NotificationLimits.BIG_TEXT),
            time = n.`when`.takeIf { it > 0 } ?: sbn.postTime,
            category = n.category?.take(NotificationLimits.NAME),
            importance = if (ranked) ranking.importance else NotificationManager.IMPORTANCE_DEFAULT,
            group = n.group?.take(NotificationLimits.NAME),
            sortKey = n.sortKey?.take(NotificationLimits.NAME),
            visibility = visibility,
            publicTitle = public?.getCharSequence(Notification.EXTRA_TITLE)?.toString()?.take(NotificationLimits.TITLE),
            publicText = public?.getCharSequence(Notification.EXTRA_TEXT)?.toString()?.take(NotificationLimits.TEXT),
            dismissable = sbn.isClearable,
            conversationTitle = style?.conversationTitle?.toString()?.take(NotificationLimits.TITLE),
            groupConversation = style?.isGroupConversation == true,
            messages = style?.messages.orEmpty().takeLast(NotificationLimits.MESSAGES).mapNotNull { m ->
                val text = m.text?.toString()?.take(NotificationLimits.MESSAGE_TEXT) ?: return@mapNotNull null
                PhoneMessage(m.person?.name?.toString()?.take(NotificationLimits.NAME), text, m.timestamp)
            },
            subText = extras.getCharSequence(Notification.EXTRA_SUB_TEXT)?.toString()?.take(NotificationLimits.TITLE),
            postTime = sbn.postTime,
            alertOnce = n.flags and Notification.FLAG_ONLY_ALERT_ONCE != 0,
        )
    }

    private fun appName(packageName: String): String = try {
        val pm = context.packageManager
        pm.getApplicationLabel(pm.getApplicationInfo(packageName, PackageManager.ApplicationInfoFlags.of(0))).toString()
    } catch (e: Exception) {
        packageName
    }

    /** The app's icon as the watch gets it: its hash and the PNG, drawn once an app while the process lives. */
    private fun icon(packageName: String): Pair<String, ByteArray>? = icons[packageName] ?: try {
        val bitmap = context.packageManager.getApplicationIcon(packageName).toBitmap(NotificationLimits.ICON_PX, NotificationLimits.ICON_PX)
        val png = ByteArrayOutputStream().also { bitmap.compress(Bitmap.CompressFormat.PNG, 100, it) }.toByteArray()
        val hash = MessageDigest.getInstance("SHA-256").digest(png).joinToString("") { "%02x".format(it) }
        (hash to png).also { icons[packageName] = it }
    } catch (e: Exception) {
        null
    }

    companion object {
        private const val TAG = "NotificationRelay"
        private const val UPDATE_INTERVAL_MS = 500L

        /** The app has notification access (the watch role grants it at pairing; the user can take it away). */
        fun hasAccess(context: Context): Boolean = context.packageName in NotificationManagerCompat.getEnabledListenerPackages(context)
    }
}

/** The app's notification listener: hands everything to [NotificationRelay]. */
class WatchListenerService : NotificationListenerService() {
    private val relay get() = (application as sh.hnet.secondos.SecondOSApplication).notifications

    override fun onListenerConnected() = relay.onListenerConnected(this)
    override fun onListenerDisconnected() = relay.onListenerDisconnected(this)
    override fun onNotificationPosted(sbn: StatusBarNotification) = relay.onPosted(sbn)
    override fun onNotificationRemoved(sbn: StatusBarNotification) = relay.onRemoved(sbn)
    override fun onNotificationRankingUpdate(rankingMap: RankingMap) = relay.onRankingChanged()
}
