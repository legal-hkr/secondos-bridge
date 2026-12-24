package sh.hnet.secondos.notifications

import android.app.KeyguardManager
import android.app.Notification
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.RemoteInput
import android.content.BroadcastReceiver
import android.content.ComponentName
import android.content.Intent
import android.content.IntentFilter
import android.os.Bundle
import android.content.Context
import android.net.Uri
import android.graphics.Bitmap
import android.os.PowerManager
import android.os.Process
import android.os.SystemClock
import android.service.notification.NotificationListenerService
import android.service.notification.NotificationListenerService.RankingMap
import android.service.notification.StatusBarNotification
import android.util.Log
import androidx.core.content.ContextCompat
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import sh.hnet.secondos.link.BlobStore
import sh.hnet.secondos.protocol.crypto.CryptoFailure
import sh.hnet.secondos.protocol.wire.ActionOutcome
import sh.hnet.secondos.protocol.wire.ActionResult
import sh.hnet.secondos.protocol.wire.IconData
import sh.hnet.secondos.protocol.wire.Message
import sh.hnet.secondos.protocol.wire.NotificationLimits
import sh.hnet.secondos.protocol.wire.NotificationPosted
import sh.hnet.secondos.protocol.wire.NotificationRemoved
import sh.hnet.secondos.protocol.wire.NotificationSet
import sh.hnet.secondos.protocol.wire.PhoneAction
import sh.hnet.secondos.protocol.wire.PhoneMessage
import sh.hnet.secondos.protocol.wire.PhoneNotification
import sh.hnet.secondos.protocol.wire.QuickReplies
import sh.hnet.secondos.protocol.wire.RunAction
import java.io.IOException

/**
 * The phone's notifications for the watch (LOGIKA-3 §4): what the notification listener sees, less what never goes
 * (ongoing ones, those marked local only, group summaries, this app's own, another profile's, suspended or switched-off
 * apps), kept as the set the watch should have. While a session wants them the watch gets the newest
 * [NotificationLimits.SHOWN]: all of them without alerting when the session starts – so a removal missed without the
 * link repairs itself –, then every change. The watch runs a notification's actions and replies here ([onRunAction]),
 * and gets the user's quick replies with every session.
 *
 * One event at a time, in order ([events]): the listener's callbacks, the session's messages and the delayed sends all
 * pass through it. Nothing of a notification's content is logged or kept on disk.
 */
class NotificationRelay(private val context: Context, private val choices: AppChoices, private val replies: QuickReplyStore, private val icons: AppIcons, private val blobs: BlobStore, private val scope: CoroutineScope) {
    private val events = Channel<suspend () -> Unit>(Channel.UNLIMITED)
    private val pictures = NotificationPictures(context, blobs)

    /** A notification's pictures as last made, by key: made again only for a newer post – the ranking changes often, and making them costs. */
    private class Pictured(val postTime: Long, val picture: String?, val avatar: String?, val messages: Map<Uri, String>)
    private val pictured = HashMap<String, Pictured>()

    // Everything below belongs to the events' coroutine
    private var listener: NotificationListenerService? = null

    /** Every notification that may go to the watch, by key. */
    private val current = HashMap<String, PhoneNotification>()

    /** The keys the watch has been sent in this session. */
    private val onWatch = HashSet<String>()

    /**
     * What came, or changed, while there was no link to the watch and nobody at the phone to see it (owner, 20 Dec
     * 2026; LOGIKA-6): once the link is back the watch has it – as everything the phone shows then – and says so.
     */
    private val missed = HashSet<String>()

    /** When the whole set last went to the watch in the session that is up (elapsed time); 0 without one. */
    private var sentAllAt = 0L

    /** When a notification last went to the watch with its alert, by key (elapsed time): one that went as the link was dying may never have arrived. */
    private val alerted = HashMap<String, Long>()
    private var send: (suspend (Message) -> Unit)? = null

    /** The session, whether or not it wants notifications: the quick replies go to it all the same. */
    private var session: (suspend (Message) -> Unit)? = null
    private val openOnPhone = OpenOnPhone(context)
    private val power = context.getSystemService(PowerManager::class.java)
    private val keyguard = context.getSystemService(KeyguardManager::class.java)
    private val lastSent = HashMap<String, Long>()
    private val delayed = HashMap<String, Job>()

    init {
        // Someone is at the phone – unlocked it, or its screen came on with nothing to unlock: what came meanwhile is
        // before their eyes there, and no news for the watch any more (D46; owner, 20 Dec 2026)
        val used = object : BroadcastReceiver() {
            override fun onReceive(c: Context, intent: Intent) {
                post { if (phoneInUse()) missed.clear() }
            }
        }
        ContextCompat.registerReceiver(context, used, IntentFilter(Intent.ACTION_USER_PRESENT).apply { addAction(Intent.ACTION_SCREEN_ON) }, ContextCompat.RECEIVER_NOT_EXPORTED)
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

    init {
        // Every change of the quick replies, and the list once it is read
        scope.launch { replies.state.filterNotNull().collect { post { sendReplies() } } }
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
        if (listener !== service) return@post
        listener = null
        // The user took the access away: nothing seen with it is kept or sent any more (review: every later session got the old set again). A passing disconnection reads everything anew
        if (!context.getSystemService(NotificationManager::class.java).isNotificationListenerAccessGranted(ComponentName(context, WatchListenerService::class.java))) {
            current.clear()
            missed.clear()
            pictured.clear()
            alerted.clear()
            sendAll()
        }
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
        // No watch to tell, and the phone's user doesn't see it there (D46): told when the watch is back
        if (session == null && !phoneInUse()) missed += notification.key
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
        pictured.keys.retainAll(next.keys)
        missed.retainAll(next.keys)
        alerted.keys.retainAll(next.keys)
    }

    // ---- The session ----

    /** The watch's switch, at the start of a session and when it changes. */
    fun onWanted(wanted: Boolean, send: suspend (Message) -> Unit) = post {
        val started = session !== send
        session = send
        if (started) sendReplies()
        this.send = if (wanted) send else null
        // A watch that takes no notifications from the phone is owed none
        if (!wanted) return@post missed.clear()
        // Their pictures, which are made only for a watch that takes them
        listener?.let(::reload)
        sendAll()
    }

    fun onSessionEnded(send: suspend (Message) -> Unit) = post {
        if (session === send) {
            settleMissed()
            sentAllAt = 0
            // What went with its alert as the link was dying may never have arrived: owed again (the watch makes
            // nothing of a notification it has already, sent a second time)
            val now = SystemClock.elapsedRealtime()
            alerted.forEach { (key, at) -> if (now - at <= DYING_MS && key in current) missed += key }
            alerted.clear()
        }
        if (this.send === send) this.send = null
        if (session === send) session = null
    }

    /** What was missed counts as told once the session has held for a while after the set went: one that died under it may have delivered nothing (review). */
    private fun settleMissed() {
        if (sentAllAt != 0L && SystemClock.elapsedRealtime() - sentAllAt >= HELD_MS) missed.clear()
    }

    private suspend fun sendReplies() {
        val list = replies.state.value ?: return
        val send = session ?: return
        try {
            send(QuickReplies(list.take(NotificationLimits.QUICK_REPLIES).map { it.take(NotificationLimits.REPLY) }))
        } catch (e: IllegalArgumentException) {
            Log.w(TAG, "Quick replies not sent: too large")
        }
    }

    /**
     * The watch runs an action (LOGIKA-3 §4): the app's own intent is sent as Android's shade would send it, with the
     * text for a reply. Only an action the watch was offered, still at its place under its title. An action that opens
     * a screen can't from the background (D56): the phone shows a notification that does.
     */
    fun onRunAction(run: RunAction, send: suspend (Message) -> Unit) = post {
        val outcome = try {
            run(run)
        } catch (e: RuntimeException) {
            // Whatever a notification this code can't read throws: the watch gets its answer all the same (review)
            ActionOutcome.FAILED
        }
        send(ActionResult(run.id, outcome.code))
    }

    private fun run(run: RunAction): ActionOutcome {
        val service = listener ?: return ActionOutcome.FAILED
        val offered = current[run.key]?.actions?.firstOrNull { it.index == run.index && it.title == run.title } ?: return ActionOutcome.GONE
        val sbn = service.getActiveNotifications(arrayOf(run.key))?.firstOrNull() ?: return ActionOutcome.GONE
        val action = sbn.notification.actions?.getOrNull(run.index) ?: return ActionOutcome.GONE
        if (action(run.index, action) != offered) return ActionOutcome.GONE
        val intent = action.actionIntent ?: return ActionOutcome.GONE
        if (intent.isActivity) {
            return if (openOnPhone.show(sbn.key, intent, offered.title, icons.label(sbn.packageName))) ActionOutcome.OPEN_ON_PHONE else ActionOutcome.FAILED
        }
        val fillIn = Intent()
        if (offered.reply) {
            // An intent that can't be filled in would run without the text
            if (intent.isImmutable) return ActionOutcome.FAILED
            val text = run.text?.take(NotificationLimits.REPLY)?.takeIf { it.isNotBlank() } ?: return ActionOutcome.FAILED
            val inputs = action.remoteInputs.orEmpty().filter { !it.isDataOnly }
            val input = inputs.firstOrNull() ?: return ActionOutcome.GONE
            // As the watch got them (cut to the limit): the whole suggestion is what the app gets
            val chosen = input.choices.orEmpty().firstOrNull { it.toString().take(NotificationLimits.CHOICE) == text }
            val choice = chosen != null
            if (!choice && !input.allowFreeFormInput) return ActionOutcome.FAILED
            RemoteInput.addResultsToIntent(inputs.toTypedArray(), fillIn, Bundle().apply { putCharSequence(input.resultKey, chosen ?: text) })
            RemoteInput.setResultsSource(fillIn, if (choice) RemoteInput.SOURCE_CHOICE else RemoteInput.SOURCE_FREE_FORM_INPUT)
        }
        return try {
            intent.send(context, 0, fillIn)
            ActionOutcome.DONE
        } catch (e: PendingIntent.CanceledException) {
            ActionOutcome.GONE
        }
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
        icons.png(hash)?.let { send(IconData(hash, it)) }
    }

    // ---- Sending ----

    /** The newest [NotificationLimits.SHOWN]: what the watch has room for. */
    private fun window(): List<PhoneNotification> = current.values.sortedByDescending { it.postTime }.take(NotificationLimits.SHOWN)

    /**
     * A session starts, or everything changed: the whole set, without alerting – but for what came while the watch
     * was away and nobody saw on the phone. That is news to the watch's wearer: the newest of it that makes itself
     * heard on the watch alerts, once for them all (several arriving together would each buzz); the others arrive
     * quietly beside it.
     */
    private suspend fun sendAll() {
        if (send == null) return
        settleMissed()
        delayed.values.forEach { it.cancel() }
        delayed.clear()
        lastSent.clear()
        val had = HashSet(onWatch)
        onWatch.clear()
        val window = window()
        trySend(NotificationSet(window.map { it.key }))
        // Not one of low importance, which is silent on the watch as on the phone, nor a change of one the watch has
        // and was to alert for once only: neither would be heard, and the alert would be spent on it (review)
        val news = window
            .filter { it.key in missed && it.importance >= NotificationManager.IMPORTANCE_DEFAULT && !(it.alertOnce && it.key in had) }
            .maxByOrNull { it.postTime }
            ?.key
        window.forEach { sendNow(it.key, silent = it.key != news) }
        sentAllAt = SystemClock.elapsedRealtime()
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
        lastSent[key] = SystemClock.elapsedRealtime()
        // Quiet while the phone is in use (D46): its user sees the notification there
        val quiet = silent || phoneInUse()
        if (trySend(NotificationPosted(notification, quiet))) {
            onWatch += key
            if (!quiet) alerted[key] = SystemClock.elapsedRealtime()
        }
    }

    /** The screen is on and unlocked. */
    private fun phoneInUse(): Boolean = power.isInteractive && !keyguard.isKeyguardLocked

    /**
     * A change of a notification the watch has: at most one every [UPDATE_INTERVAL_MS] a notification, the last
     * state winning (a download's progress): Android on the watch drops updates that come too fast.
     */
    private suspend fun sendPaced(key: String) {
        val wait = lastSent[key]?.let { UPDATE_INTERVAL_MS - (SystemClock.elapsedRealtime() - it) } ?: 0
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
        pictured.remove(key)
        missed.remove(key)
        alerted.remove(key)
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
        // Each message's picture goes with it (D78: only the last one's left the others a word where a picture was)
        val messages = style?.messages.orEmpty().takeLast(NotificationLimits.MESSAGES)
        val before = pictured[sbn.key]
        val made = before?.takeIf { known -> known.postTime == sbn.postTime && (listOfNotNull(known.picture, known.avatar) + known.messages.values).all { it in blobs } }
            // Nobody to take them: none are made (review: every one was, with the watch switched off too)
            ?: if (send == null) Pictured(sbn.postTime, picture = null, avatar = null, messages = emptyMap()) else Pictured(
                sbn.postTime,
                picture = if (style == null) pictures.picture(n) else null,
                // One avatar a notification (D77): in a group no one sender stands for it
                avatar = pictures.avatar(n, messages.lastOrNull { it.person != null }?.person?.icon?.takeIf { style?.isGroupConversation != true }?.toIcon(context)),
                // A conversation is posted again with every message: the pictures made for the last post aren't made again
                messages = messages.mapNotNull { m ->
                    val uri = m.dataUri?.takeIf { m.dataMimeType?.startsWith("image/") == true } ?: return@mapNotNull null
                    val hash = before?.messages?.get(uri)?.takeIf { it in blobs } ?: pictures.messagePicture(uri, m.dataMimeType) ?: return@mapNotNull null
                    uri to hash
                }.toMap(),
            ).also { pictured[sbn.key] = it }
        val visibility = ranking.lockscreenVisibilityOverride.takeIf { ranked && it != NotificationListenerService.Ranking.VISIBILITY_NO_OVERRIDE } ?: n.visibility
        return PhoneNotification(
            key = sbn.key,
            packageName = sbn.packageName,
            appName = icons.label(sbn.packageName).take(NotificationLimits.NAME),
            iconHash = icons.hash(sbn.packageName),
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
            messages = messages.mapNotNull { m ->
                val text = m.text?.toString()?.take(NotificationLimits.MESSAGE_TEXT) ?: return@mapNotNull null
                PhoneMessage(m.person?.name?.toString()?.take(NotificationLimits.NAME), text, m.timestamp, m.dataUri?.let(made.messages::get))
            },
            subText = extras.getCharSequence(Notification.EXTRA_SUB_TEXT)?.toString()?.take(NotificationLimits.TITLE),
            postTime = sbn.postTime,
            alertOnce = n.flags and Notification.FLAG_ONLY_ALERT_ONCE != 0,
            actions = n.actions.orEmpty().mapIndexedNotNull(::action).take(NotificationLimits.ACTIONS),
            pictureHash = made.picture,
            avatarHash = made.avatar,
        )
    }

    /**
     * An action as the watch gets it, or null for one it can't run: Android's own suggestions (contextual), one that
     * asks for the phone to be unlocked first, one that wants a picture, a reply with nothing to choose or type.
     */
    private fun action(index: Int, action: Notification.Action): PhoneAction? {
        if (action.actionIntent == null || action.isContextual || action.isAuthenticationRequired) return null
        val title = action.title?.toString()?.trim()?.take(NotificationLimits.ACTION_TITLE)?.takeIf { it.isNotEmpty() } ?: return null
        val inputs = action.remoteInputs.orEmpty()
        if (inputs.isEmpty()) return PhoneAction(index, title)
        val input = inputs.firstOrNull { !it.isDataOnly } ?: return null
        val choices = input.choices.orEmpty().map { it.toString().take(NotificationLimits.CHOICE) }.filter { it.isNotBlank() }.take(NotificationLimits.CHOICES)
        if (choices.isEmpty() && !input.allowFreeFormInput) return null
        return PhoneAction(index, title, reply = true, choices = choices, freeForm = input.allowFreeFormInput)
    }

    companion object {
        private const val TAG = "NotificationRelay"
        private const val UPDATE_INTERVAL_MS = 500L

        /** A session that lasted this long after the set went has delivered it. */
        private const val HELD_MS = 10_000L

        /** How long before a session's end what was sent may have gone into a link already dead: both sides notice a lost link only after a while. */
        private const val DYING_MS = 30_000L

        /** The app has notification access (the watch role grants it at pairing; the user can take it away). */
        fun hasAccess(context: Context): Boolean = context.packageName in NotificationManagerCompat.getEnabledListenerPackages(context)
    }
}

/** The app's notification listener: hands everything to [NotificationRelay]. */
class WatchListenerService : NotificationListenerService() {
    private val relay get() = (application as sh.hnet.secondos.SecondOSApplication).notifications

    private val media get() = (application as sh.hnet.secondos.SecondOSApplication).media

    override fun onListenerConnected() {
        relay.onListenerConnected(this)
        // Media sessions are shown to an app only while its listener is connected
        media.onListenerConnected()
    }

    override fun onListenerDisconnected() {
        relay.onListenerDisconnected(this)
        media.onListenerDisconnected()
    }
    override fun onNotificationPosted(sbn: StatusBarNotification) = relay.onPosted(sbn)
    override fun onNotificationRemoved(sbn: StatusBarNotification) = relay.onRemoved(sbn)
    override fun onNotificationRankingUpdate(rankingMap: RankingMap) = relay.onRankingChanged()
}
