package sh.hnet.watch.bridge

import android.app.AlarmManager
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothSocket
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.database.ContentObserver
import android.os.BatteryManager
import android.os.Build
import android.os.PowerManager
import android.os.SystemClock
import android.provider.Settings
import android.util.Log
import androidx.core.content.ContextCompat
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import sh.hnet.secondos.protocol.handshake.HandshakeRefused
import sh.hnet.secondos.protocol.handshake.PairingSecretFailed
import sh.hnet.secondos.protocol.handshake.WatchHandshake
import sh.hnet.secondos.protocol.link.SecureChannel
import sh.hnet.secondos.protocol.link.StreamFrameChannel
import sh.hnet.secondos.protocol.wire.ActionResult
import sh.hnet.secondos.protocol.wire.Agreement
import sh.hnet.secondos.protocol.wire.BlobChunk
import sh.hnet.secondos.protocol.wire.BlobRequest
import sh.hnet.secondos.protocol.wire.BlobAssembler
import sh.hnet.secondos.protocol.wire.MediaState
import sh.hnet.secondos.protocol.wire.Codec
import sh.hnet.secondos.protocol.wire.DeviceInfo
import sh.hnet.secondos.protocol.wire.DeviceState
import sh.hnet.secondos.protocol.wire.DndState
import sh.hnet.secondos.protocol.wire.FaceLimits
import sh.hnet.secondos.protocol.wire.FacePreview
import sh.hnet.secondos.protocol.wire.FacePreviewRequest
import sh.hnet.secondos.protocol.wire.FaceStyle
import sh.hnet.secondos.protocol.wire.FaceStyleRequest
import sh.hnet.secondos.protocol.wire.Forget
import sh.hnet.secondos.protocol.wire.FacesState
import sh.hnet.secondos.protocol.wire.KeptStyles
import sh.hnet.secondos.protocol.wire.KeptStylesRequest
import sh.hnet.secondos.protocol.wire.Frame
import sh.hnet.secondos.protocol.wire.Goodbye
import sh.hnet.secondos.protocol.wire.GoodbyeReason
import sh.hnet.secondos.protocol.wire.HealthKinds
import sh.hnet.secondos.protocol.wire.HealthSegments
import sh.hnet.secondos.protocol.wire.HealthTaken
import sh.hnet.secondos.protocol.wire.HealthWanted
import sh.hnet.secondos.protocol.wire.HealthWorkout
import sh.hnet.secondos.protocol.wire.HealthWorkoutTaken
import sh.hnet.secondos.protocol.wire.Hello
import sh.hnet.secondos.protocol.wire.Message
import sh.hnet.secondos.protocol.wire.IconData
import sh.hnet.secondos.protocol.wire.Negotiation
import sh.hnet.secondos.protocol.wire.NotificationPosted
import sh.hnet.secondos.protocol.wire.NotificationRemoved
import sh.hnet.secondos.protocol.wire.NotificationSet
import sh.hnet.secondos.protocol.wire.OpenMode
import sh.hnet.secondos.protocol.wire.OptionKeys
import sh.hnet.secondos.protocol.wire.OptionValue
import sh.hnet.secondos.protocol.wire.OptionsState
import sh.hnet.secondos.protocol.wire.Ping
import sh.hnet.secondos.protocol.wire.Pong
import sh.hnet.secondos.protocol.wire.QuickReplies
import sh.hnet.secondos.protocol.wire.Service
import sh.hnet.secondos.protocol.wire.SetFace
import sh.hnet.secondos.protocol.wire.SetFaceStyle
import sh.hnet.secondos.protocol.wire.SetFaceVisible
import sh.hnet.secondos.protocol.wire.SetKeptStyle
import sh.hnet.secondos.protocol.wire.SetOption
import sh.hnet.secondos.protocol.wire.TimeChanged
import sh.hnet.secondos.protocol.wire.TimeRequest
import sh.hnet.secondos.protocol.wire.TimeResponse
import sh.hnet.secondos.protocol.wire.Unsupported
import sh.hnet.secondos.protocol.wire.WatchTimeStatus
import sh.hnet.watch.bridge.system.WatchPlatform
import java.io.IOException
import java.security.SecureRandom
import java.util.TimeZone
import java.util.concurrent.atomic.AtomicLong
import sh.hnet.secondos.protocol.crypto.CryptoFailure
import java.util.concurrent.TimeUnit
import java.util.concurrent.CountDownLatch

/** The services the watch speaks (LOGIKA-2 §5, LOGIKA-3 §3). */
private val WATCH_SERVICES = listOf(Service.CORE, Service.DEVICE, Service.TIME, Service.OPTIONS, Service.PAIRING, Service.NOTIFICATIONS, Service.MEDIA, Service.BLOBS, Service.FACES, Service.HEALTH)

/** How often the watch asks for the time while connected (LOGIKA-1 §6). */
private const val TIME_INTERVAL_MS = 6 * 60 * 60_000L

/** How long the options wait after a change before they are read: several settings change together. */
private const val OPTIONS_SETTLE_MS = 150L

/** How many times, and how far apart, the watch's apps are asked what tells of a changed option. */
private const val FOLLOW_ATTEMPTS = 5
private const val FOLLOW_RETRY_MS = 30_000L

/** How many times, and how far apart, the launcher is asked for a face's picture it named but doesn't have yet. */
private const val BLOB_ATTEMPTS = 3
private const val BLOB_RETRY_MS = 3000L

/** How many pictures of options not applied wait to be drawn at most: what a phone shows of them at a time, and some. */
private const val PREVIEWS_WANTED = 16

/** A blob's name: a SHA-256 in hexadecimal. */

/** The options the bridge keeps itself: an app's option under one of these keys isn't passed on. */
private val OWN_OPTIONS = setOf(OptionKeys.FROM_PHONE_NOTIFICATIONS, OptionKeys.FROM_PHONE_MEDIA, OptionKeys.FROM_PHONE_TIME, OptionKeys.FROM_PHONE_HEALTH)

/** How long a Forget waits for the phone to close the channel. */
private const val FORGET_DELIVERY_MS = 3_000L

/** How long after a quarter of an hour has ended its steps are looked at for the phone, and how much later than that the system may make it. */
private const val HEALTH_SETTLE_MS = 10_000L
private const val HEALTH_WINDOW_MS = 60_000L

/** How long the phone has to say it took what it was sent, before that is offered again. */
private const val HEALTH_ANSWER_MS = 2 * 60_000L

/**
 * One phone's session on the watch: the handshake (a session or a pairing), Hello, then the stage-1 services – device
 * state both ways, the time the watch asks for, the options the phone sets, forgetting (LOGIKA-2 §5, §6, §8).
 */
class WatchSession(private val bridge: Bridge, private val socket: BluetoothSocket) {
    /** The device at the channel's other end. */
    val address: String = socket.remoteDevice.address
    private val context = bridge.context
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default + CoroutineExceptionHandler { _, e -> Log.e(TAG, "Unhandled", e) })
    private val ids = AtomicLong()
    private val revisions = AtomicLong()
    private var secure: SecureChannel? = null
    private var receivers = emptyList<BroadcastReceiver>()
    private var observer: ContentObserver? = null

    /** Android's broadcasts that tell of a changed option ([followOptions]). */
    private var optionReceiver: BroadcastReceiver? = null

    // The options thread only (Bridge.optionsHandler):
    /** Which of the watch's apps has each option, from the options last read. */
    private var optionOwners = emptyMap<String, OptionsClient>()

    /** The options the phone last got: the same again isn't sent. */
    private var sentOptions: List<OptionValue>? = null
    private val optionsChanged = Runnable { sendOptions(force = false) }

    /** The faces the phone last got: the same again aren't sent. */
    private var sentFaces: FacesState? = null

    /** How many of the phone's choices among the faces this session took to the launcher ([FacesState.answered]). */
    private var facesAnswered = 0

    /** The face whose settings the phone follows (it asked for them in this session), what it last got of them, and how many of its changes were taken ([FaceStyle.answered]). */
    private var styleFollowed: String? = null
    private var sentStyle: FaceStyle? = null
    private var stylesAnswered = 0

    /** The styles the launcher keeps for its faces, for the phone's backup: how many the phone gave in this session ([KeptStyles.answered]) and the token of its last asking. */
    private var keptAnswered = 0
    private var keptToken = 0
    private val facesChangedThenStyle = Runnable {
        sendFaces(force = false)
        sendStyle(force = false)
    }

    /**
     * The pictures of options not applied the phone asked for and the watch hasn't drawn yet. Each is a drawing of
     * the face, a second or so: one is drawn at a turn of the options thread and the next goes to the back of its
     * queue, so a change of a setting, a picture asked for or a state to send never waits for them all (review).
     */
    private val previewsWanted = ArrayDeque<FacePreviewRequest>()
    private val drawPreview = Runnable { drawNextPreview() }
    private var facesObserver: ContentObserver? = null
    private var workoutsObserver: ContentObserver? = null
    private val adapter: BluetoothAdapter? = context.getSystemService(BluetoothManager::class.java)?.adapter

    /** The time request in flight: its nonce and when it left (elapsed real time). */
    @Volatile private var timeAsked: Pair<Long, Long>? = null

    /** Past Hello, versions agreed. */
    @Volatile var ready = false
        private set

    /** The phone's static key this session was authenticated with. */
    @Volatile var phoneStatic: ByteArray? = null
        private set

    /** The phone speaks the notification service too. */
    private var notifications = false

    /** And the media service (it names app icons as the notifications do, so only with them). */
    private var media = false
    private var blobs = false

    /** The phone may ask for what the options and the faces name – lists of choices, pictures – whatever else was agreed. */
    private var optionBlobs = false

    /** The phone speaks the faces service. */
    private var faces = false

    /** The phone and the watch agreed on the faces' kept styles too (the faces service from its third version). */
    private var keptStyles = false

    /** The phone speaks the health service. */
    private var health = false

    /** … and knows of workouts (from the service's second version; they travel as blobs). */
    private var workouts = false

    // The options thread only:
    /** The phone said it takes health data now ([HealthWanted]); nothing is sent before. */
    private var healthWanted = false

    /** The kinds of them it writes down ([HealthKinds]). */
    private var healthKinds = 0

    /** What was sent and not answered yet, the last token given and when that left (elapsed real time): one message at a time. */
    private var healthSent: HealthSegments? = null
    private var healthToken = 0
    private var healthSentAt = 0L

    /** A workout named to the phone, until it answers: of these two, too, only one waits at a time. [kinds]: what it was read with. */
    private class SentWorkout(val token: Int, val id: Long, val kinds: Int, val hash: String, val data: ByteArray) {
        /** The phone asked for it: it gets it once. */
        var asked = false
    }

    private var workoutSent: SentWorkout? = null
    private val workoutTurns = WorkoutTurns()

    /** While a workout is on its way: a watch that fell asleep in between would leave the rest of it for its next waking. */
    private val workoutAwake = context.getSystemService(PowerManager::class.java).newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "SecondOS:workout").apply { setReferenceCounted(false) }

    /**
     * After each quarter of an hour, on the options thread. An alarm that doesn't wake the watch: on time while it is
     * awake, otherwise as it next wakes – a timer of the session's own would count only the time the watch is awake,
     * and a sleeping watch has nobody waiting for its steps.
     */
    private val healthAlarm = AlarmManager.OnAlarmListener {
        if (!closed) {
            workoutTurns.begin()
            sendHealth()
        }
        // Under the lock close() takes: never set again after it closed
        synchronized(this) { if (!closed) scheduleHealth() }
    }

    /** What the notifications send: written by a coroutine of the session, so their callers (the main thread too) never wait for the link. */
    private val outbox = Channel<Message>(Channel.UNLIMITED)

    // The same function object for the whole session: the notifications know their session by it
    private val sendNotification: (Message) -> Unit = { message -> if (outbox.trySend(message).isFailure) bridge.notifications.onNotDelivered(message) }

    /** Closed once: start() and close() run on different threads (review: receivers registered after close leaked). */
    @Volatile private var closed = false

    /** Counts down when run() has ended: the phone closed the channel, or this side did. */
    private val ended = CountDownLatch(1)

    /**
     * Runs the session to its end, on the calling (I/O) thread. [onAuthenticated]: past the handshake and Hello – the
     * bridge then makes this the session (an older one goes only now, review 17 Dec 2026); false when the phone was
     * forgotten meanwhile (review: a forget during the handshake), and the phone is told so.
     */
    fun run(onAuthenticated: () -> Boolean) {
        val channel = StreamFrameChannel(socket.inputStream, socket.outputStream) { socket.close() }
        // Blocking reads can't be cancelled: a phone that stops halfway gets its socket closed
        val watchdog = scope.launch {
            delay(HANDSHAKE_TIMEOUT_MS)
            Log.i(TAG, "Handshake timed out")
            socket.close()
        }
        var pairing = false
        try {
            val accepted = WatchHandshake.accept(channel, bridge.pairingState, SecureRandom())
            val channelUp = accepted.channel
            secure = channelUp
            pairing = accepted.mode != OpenMode.SESSION
            if (pairing) bridge.onPairingConnecting()
            val local = localHello()
            send(local)
            val frames = ArrayDeque(accepted.firstFrames)
            var remote: Hello? = null
            while (remote == null) {
                if (frames.isEmpty()) frames.addAll(channelUp.receive())
                remote = Codec.decode(frames.removeFirst()) as? Hello
            }
            when (val agreement = Negotiation.agree(local, remote)) {
                is Agreement.Mismatch -> {
                    // The phone app newer than this SecondOS: update the watch (the app's oldest); else update the app (its newest)
                    bridge.mismatch = if (agreement.peerIsNewer) LinkContract.MISMATCH_UPDATE_WATCH to remote.systemMin else LinkContract.MISMATCH_UPDATE_PHONE to remote.systemMax
                    send(Goodbye(GoodbyeReason.VERSION.code))
                    if (pairing) bridge.onPairingFailed()
                    return
                }
                is Agreement.Agreed -> {
                    bridge.mismatch = null
                    notifications = agreement.has(Service.NOTIFICATIONS)
                    // Pictures come as blobs: covers – no media without them –, and those of notifications
                    blobs = notifications && agreement.has(Service.BLOBS)
                    optionBlobs = agreement.has(Service.BLOBS)
                    faces = agreement.has(Service.FACES)
                    keptStyles = faces && (agreement.services[Service.FACES.id] ?: 0) >= 3
                    health = agreement.has(Service.HEALTH)
                    workouts = optionBlobs && (agreement.services[Service.HEALTH.id] ?: 0) >= 2
                    media = blobs && agreement.has(Service.MEDIA)
                }
            }
            watchdog.cancel()
            if (pairing && !bridge.commitPairing(accepted.offer, accepted.phoneStatic, socket.remoteDevice.address, remote.device?.name)) {
                // The code changed or another phone won meanwhile: this pairing doesn't count
                Log.i(TAG, "Pairing not committed")
                bridge.onPairingFailed()
                return
            }
            phoneStatic = accepted.phoneStatic
            ready = true
            if (!onAuthenticated()) {
                Log.i(TAG, "Phone forgotten during the handshake: told")
                send(Forget())
                awaitPeerClose()
                return
            }
            if (bridge.store.phoneKey != null) remote.device?.name?.let { bridge.store.phoneName = it }
            Log.i(TAG, "Session up")
            start()
            while (true) {
                if (frames.isEmpty()) frames.addAll(channelUp.receive())
                if (!handle(frames.removeFirst())) return
            }
        } catch (e: HandshakeRefused) {
            // A wrong typed code took its attempt already; nothing else changes (a refusal is only a hint)
            Log.i(TAG, "Refused: ${e.reason}")
        } catch (e: PairingSecretFailed) {
            // The QR code's secret was used and didn't match: the watch shows a new code
            Log.i(TAG, "Pairing secret failed")
            bridge.onPairingFailed()
        } catch (e: Exception) {
            // IOException (the link went), a crypto failure (a broken or forged message), a malformed message. A
            // pairing that got past its handshake fails visibly; earlier, nothing of the offer was used (review).
            Log.i(TAG, "Session ended: ${e.javaClass.simpleName}")
            if (pairing && !ready) bridge.onPairingFailed()
        } finally {
            close()
            ended.countDown()
        }
    }

    /** Waits for the phone to close the channel after a Forget (it does on receiving it), at most [FORGET_DELIVERY_MS]. */
    private fun awaitPeerClose() {
        val channel = secure ?: return
        // Reads block: past the limit the channel is closed (review: a phone that sent nothing held the thread)
        val limit = scope.launch {
            delay(FORGET_DELIVERY_MS)
            socket.close()
        }
        try {
            while (true) channel.receive()
        } catch (_: Exception) {
            // The phone closed it (the Forget arrived), or the limit did
        } finally {
            limit.cancel()
        }
    }

    /** Waits for run() to end: a session still in its handshake when the phone was forgotten (its watchdog ends it). */
    fun awaitEnd() {
        ended.await(HANDSHAKE_TIMEOUT_MS + FORGET_DELIVERY_MS, TimeUnit.MILLISECONDS)
    }

    /**
     * "Zapomnij" on the watch while connected: the Forget, then up to [FORGET_DELIVERY_MS] for the phone to close the
     * channel – closing first, or removing the bond, cuts the link before the message leaves (owner's test, 17 Dec
     * 2026: the phone saw only a lost connection). Blocking: called off the main and binder threads.
     */
    fun forgetAndWait() {
        send(Forget())
        if (!ended.await(FORGET_DELIVERY_MS, TimeUnit.MILLISECONDS)) Log.i(TAG, "Forget: the phone didn't close in time")
        close()
    }

    /** What runs while the session is up: the first state, the time, the watch's own events. */
    private fun start() {
        send(watchDeviceState())
        pushOptions(force = true)
        if (faces) onOptions {
            // Followed first, read after: a change between the two isn't missed (review)
            followFaces()
            sendFaces(force = true)
        }
        send(timeStatus())
        askTime()
        register()
    }

    /** The periodic time request and the watch's own events; nothing once closed (start and close race, review). */
    private fun register(): Unit = synchronized(this) {
        if (closed) return
        if (notifications) {
            scope.launch(Dispatchers.IO) { for (message in outbox) if (!trySend(message)) bridge.notifications.onNotDelivered(message) }
            // Here, under the lock close() takes: never registered after it closed (review)
            // Before who asks for pictures
            if (blobs) bridge.blobs.onSessionUp(sendNotification)
            bridge.notifications.onSessionUp(sendNotification)
            // Do Not Disturb is part of the same service; a phone that doesn't share it ignores the state and sends none
            bridge.dnd.sync.onSessionUp(sendNotification)
            if (media) bridge.media.onSessionUp(sendNotification)
        }
        scope.launch {
            while (true) {
                delay(TIME_INTERVAL_MS)
                askTime()
            }
        }
        // A quarter of an hour that has ended is the phone's to get: looked at a moment after each (health LOGIKA §29)
        if (health) scheduleHealth()
        if (workouts) onOptions { followWorkouts() }
        val events = object : BroadcastReceiver() {
            override fun onReceive(c: Context, intent: Intent) {
                when (intent.action) {
                    Intent.ACTION_BATTERY_CHANGED -> sendBatteryIfChanged()
                    Intent.ACTION_TIMEZONE_CHANGED -> send(timeStatus())
                    // The alarm after each quarter of an hour stands at a time of the clock: a clock set back would
                    // leave it that far away (review)
                    Intent.ACTION_TIME_CHANGED -> if (health) synchronized(this@WatchSession) { if (!closed) scheduleHealth() }
                    BluetoothAdapter.ACTION_LOCAL_NAME_CHANGED -> {
                        send(watchDeviceState())
                        pushOptions()
                    }
                }
            }
        }
        val filter = IntentFilter().apply {
            addAction(Intent.ACTION_BATTERY_CHANGED)
            addAction(Intent.ACTION_TIMEZONE_CHANGED)
            addAction(Intent.ACTION_TIME_CHANGED)
            addAction(BluetoothAdapter.ACTION_LOCAL_NAME_CHANGED)
        }
        ContextCompat.registerReceiver(context, events, filter, ContextCompat.RECEIVER_EXPORTED)
        receivers = listOf(events)
        // The apps are asked what to follow off this lock: they may take a moment to start
        onOptions { followOptions(FOLLOW_ATTEMPTS) }
    }

    /** Handles one frame; false ends the session. */
    private fun handle(frame: Frame): Boolean {
        when (val message = Codec.decode(frame)) {
            null -> send(Unsupported(frame.service, frame.type), replyTo = frame.id)
            is Ping -> send(Pong(message.nonce), replyTo = frame.id)
            is Goodbye -> {
                if (message.goodbyeReason == GoodbyeReason.FORGOTTEN) bridge.forgetLocally(removedOnPhone = true)
                return false
            }
            is Forget -> {
                bridge.forgetLocally(removedOnPhone = true)
                return false
            }
            is DeviceState -> {
                bridge.phoneBattery = message.batteryLevel to (message.charging == true)
                if (bridge.store.phoneKey != null) message.name?.let { bridge.store.phoneName = it }
                bridge.changed()
            }
            is TimeResponse -> onTime(message)
            is TimeChanged -> askTime()
            is SetOption -> setOption(message)
            // The phone's choices among the faces: to the launcher, then the faces as they are now – changed, or as
            // they were for a choice that wasn't taken; a face that starts tells of itself as it goes
            is SetFace -> if (faces) onOptions {
                bridge.faces.set(message.id)
                facesAnswered++
                sendFaces(force = true)
            }
            is SetFaceVisible -> if (faces) onOptions {
                bridge.faces.setVisible(message.id, message.visible)
                facesAnswered++
                sendFaces(force = true)
            }
            // Editing the face on the watch (LOGIKA-5 §10): its settings, followed from the first asking; the phone's
            // changes, each answered with the settings as they are now; how an option would look
            is FaceStyleRequest -> if (faces) onOptions {
                styleFollowed = message.id
                sendStyle(force = true)
            }
            is SetFaceStyle -> if (faces) onOptions {
                // The pictures asked for were of the face as it was: not drawn any more, and the phone is told so
                dropPreviews(previewsWanted.size)
                bridge.faces.setStyle(message.id, message.values)
                stylesAnswered++
                styleFollowed = message.id
                sendStyle(force = true)
            }
            is FacePreviewRequest -> if (faces) onOptions {
                previewsWanted.addLast(message)
                // No more than a page of them waits: the oldest give way (also to a phone that asks without end)
                dropPreviews(previewsWanted.size - PREVIEWS_WANTED)
                if (previewsWanted.size == 1) onOptions(work = drawPreview)
            }
            is KeptStylesRequest -> if (keptStyles) onOptions {
                keptToken = message.token
                sendKeptStyles()
            }
            is SetKeptStyle -> if (keptStyles) onOptions {
                // The face on the watch may change with it: the pictures asked for were of it as it was
                dropPreviews(previewsWanted.size)
                bridge.faces.setKeptStyle(message.id, message.values)
                keptAnswered++
                sendKeptStyles()
            }
            is NotificationSet -> bridge.notifications.onSet(message.keys)
            is NotificationPosted -> bridge.notifications.onPosted(message.notification, message.silent)
            is NotificationRemoved -> bridge.notifications.onRemoved(message.key)
            is IconData -> bridge.notifications.onIcon(message)
            is ActionResult -> bridge.notifications.onActionResult(message)
            is QuickReplies -> bridge.notifications.onQuickReplies(message.replies)
            is DndState -> bridge.dnd.sync.onRemote(message)
            is MediaState -> bridge.media.onState(message)
            // The phone takes health data, or no longer; and its word on what it was sent (health LOGIKA §29)
            is HealthWanted -> if (health) onOptions {
                healthKinds = HealthKinds.of(message.kinds)
                healthWanted = message.wanted && healthKinds != 0
                workoutTurns.startAnew()
                sendHealth()
            }
            is HealthTaken -> if (health) onOptions {
                val sent = healthSent
                if (sent != null && message.token == healthToken) {
                    healthSent = null
                    // What the phone took the health app counts as taken. All of it, or with more waiting behind, and
                    // recorded: that follows now – one thing that must wait (a day that hasn't begun where the phone
                    // is) doesn't hold up everything else (review). Less, or not recorded (the same would go again
                    // at once, for as long as that lasts – review): the rest waits for the next quarter, or for the
                    // phone to want it again
                    val taken = HealthSegments(
                        sent.token,
                        sent.segments.take(message.taken.coerceAtLeast(0)),
                        heart = sent.heart.take(message.heart.coerceAtLeast(0)),
                        resting = sent.resting.take(message.resting.coerceAtLeast(0)),
                    )
                    val phone = phoneStatic
                    // The kinds it wrote are its latest word on what it takes: it may have been allowed another kind,
                    // or lost one, since it last said so, and says that next
                    healthKinds = HealthKinds.of(message.kinds)
                    val recorded = !taken.empty && phone != null && bridge.health.taken(taken, phone, healthKinds)
                    if (recorded && (sent.more || taken == sent)) sendHealth()
                }
            }
            is HealthWorkoutTaken -> if (workouts) onOptions {
                val sent = workoutSent
                if (sent != null && message.token == sent.token) {
                    letGoOfWorkout()
                    healthKinds = HealthKinds.of(message.kinds)
                    val phone = phoneStatic
                    // With what it was read with, as far as the phone could write that; a kind it was allowed since
                    // then brings the workout again
                    val recorded = message.taken && phone != null && bridge.health.workoutTaken(sent.id, sent.kinds and healthKinds, phone, healthKinds)
                    if (!recorded) workoutTurns.notTaken(sent.id)
                    sendHealth()
                }
            }
            is BlobChunk -> bridge.blobs.onChunk(message)
            // The phone asks for something of the options or the faces: a list of choices, a picture (LOGIKA-5)
            is BlobRequest -> if (optionBlobs) onOptions { sendBlob(message.hash) }
            else -> Unit
        }
        return true
    }

    // ---- Time (LOGIKA-2 §5) ----

    private fun askTime() {
        if (!bridge.store.timeFromPhone) {
            Log.i(TAG, "Time not asked: time from the phone is off")
            return
        }
        val nonce = SystemClock.elapsedRealtime()
        timeAsked = nonce to nonce
        send(TimeRequest(nonce))
        Log.i(TAG, "Time asked")
    }

    /** The phone's time, corrected by half the round trip; the zone when the watch takes it (D45). */
    private fun onTime(response: TimeResponse) {
        val asked = timeAsked
        if (asked == null || response.nonce != asked.first) {
            Log.i(TAG, "Time answer not for the last request: ignored")
            return
        }
        timeAsked = null
        val now = SystemClock.elapsedRealtime()
        val roundTrip = now - asked.second
        val utc = response.utcMillis + roundTrip / 2
        // The difference only, in seconds, and the zone: enough to see what was applied (no other data)
        Log.i(TAG, "Time from the phone: ${(utc - System.currentTimeMillis()) / 1000} s off, round trip $roundTrip ms, zone ${response.zoneId}")
        if (bridge.store.timeFromPhone) WatchPlatform.suggestPhoneTime(context, now, utc)
        if (bridge.store.zoneFromPhone) {
            val current = TimeZone.getDefault().id
            val zone = PhoneZone.of(response, current)
            if (zone != response.zoneId) Log.i(TAG, "The watch's zone for it: ${zone ?: "none"}")
            if (zone != null && zone != current) WatchPlatform.suggestPhoneZone(context, zone)
        }
        send(timeStatus())
    }

    private fun timeStatus() = WatchTimeStatus(zoneFromPhone = bridge.store.timeFromPhone && bridge.store.zoneFromPhone, zoneId = TimeZone.getDefault().id)

    fun onFlagsChanged() {
        pushOptions()
        send(timeStatus())
        askTime()
        if (health) onOptions { sendHealth() }
    }

    // ---- Device state ----

    private var lastBattery: Pair<Int?, Boolean>? = null

    private fun watchDeviceState(): DeviceState {
        val battery = context.getSystemService(BatteryManager::class.java)
        val level = battery.getIntProperty(BatteryManager.BATTERY_PROPERTY_CAPACITY).takeIf { it in 0..100 }
        return DeviceState(revisions.incrementAndGet(), level, battery.isCharging, watchName())
    }

    private fun sendBatteryIfChanged() {
        val state = watchDeviceState()
        val key = state.batteryLevel to (state.charging == true)
        if (key != lastBattery) {
            lastBattery = key
            send(state)
        }
    }

    /**
     * The watch's name: Android's device name, which Settings' "Nazwa zegarka" sets and the options give – one name
     * everywhere (review: Bluetooth's, set a moment later or not at all while Bluetooth is off, made the phone's
     * record flip between the two); Bluetooth's for a watch never named.
     */
    private fun watchName(): String? =
        Settings.Global.getString(context.contentResolver, Settings.Global.DEVICE_NAME)?.takeIf { it.isNotEmpty() } ?: adapter?.let { WatchPlatform.name(it) }

    // ---- Options (LOGIKA-2 §8, LOGIKA-5) ----
    // All of it on the bridge's options thread, one thing after another: the watch's apps answer in their own time
    // (Settings may have to start), which must hold up neither the link's reader nor the main thread, and the
    // session's states leave in the order they were read (review).

    /** [work] on the options thread, unless the session closes first. */
    private fun onOptions(delay: Long = 0, work: Runnable) {
        bridge.optionsHandler.postAtTime(work, this, SystemClock.uptimeMillis() + delay)
    }

    /** The options to the phone; [force]: also when they are as the phone has them (what it asked for was refused). */
    private fun pushOptions(force: Boolean = false) = onOptions { sendOptions(force) }

    private fun sendOptions(force: Boolean) {
        val options = readOptions()
        // The uptime is another number each time: a state for it alone would follow every change of the screen's
        // brightness setting, which moves with the light (review)
        val told = options.filter { it.key != OptionKeys.ABOUT_UPTIME }
        if (!force && told == sentOptions) return
        sentOptions = told
        try {
            send(OptionsState(revisions.incrementAndGet(), options))
        } catch (e: IllegalArgumentException) {
            // More than a frame holds: nothing the watch's own apps give comes near it
            Log.w(TAG, "Options not sent: too large")
        }
    }

    /**
     * What the phone asked for by its hash, from whichever of the watch's apps has it, in pieces; or the word that
     * the watch has no such thing (an empty piece), so the phone doesn't wait.
     */
    private fun sendBlob(hash: String, attemptsLeft: Int = BLOB_ATTEMPTS) {
        // Not a hash at all: nothing to answer, and nothing of the phone's to send back (review: an echo as long as a frame broke the bridge)
        if (!BlobAssembler.isHash(hash)) return
        val workout = workoutSent
        if (workout != null && workout.hash == hash) {
            if (!workout.asked) {
                workout.asked = true
                sendWorkout(workout, BlobAssembler.split(hash, workout.data))
            }
            return
        }
        val data = bridge.optionSources.firstNotNullOfOrNull { it.blob(hash) } ?: bridge.faces.blob(hash)
        // A face's picture that the launcher named and can't give this moment – it has just started again, the face
        // hasn't drawn yet: asked again before the phone is told there is none, for the phone asks once (review)
        if (data == null && attemptsLeft > 1 && bridge.faces.names(hash)) {
            onOptions(BLOB_RETRY_MS) { sendBlob(hash, attemptsLeft - 1) }
            return
        }
        try {
            if (data == null) send(BlobChunk(hash)) else BlobAssembler.split(hash, data).forEach { send(it) }
        } catch (e: IllegalArgumentException) {
            // More than a frame holds: a piece is far smaller
            Log.w(TAG, "Blob not sent: too large")
        }
    }

    /** The faces to the phone (LOGIKA-5 §8); [force]: also when they are as the phone has them (what it asked for wasn't taken). */
    private fun sendFaces(force: Boolean) {
        // Nothing to say yet (the watch not unlocked since it started): the launcher tells when there is
        val state = (bridge.faces.get() ?: return).copy(answered = facesAnswered)
        if (!force && state == sentFaces) return
        sentFaces = state
        try {
            send(state)
            // How many, never which: the faces are the user's
            Log.i(TAG, "Faces sent: ${state.faces.size}")
        } catch (e: IllegalArgumentException) {
            // More than a frame holds: the faces of a watch come nowhere near it
            Log.w(TAG, "Faces not sent: too large")
        }
    }

    /** The styles the launcher keeps for its faces, named for the phone to ask for: what it asked, and what is kept once it gave one. */
    private fun sendKeptStyles() = send(KeptStyles(bridge.faces.keptStyles(), keptAnswered, keptToken))

    /** [healthAlarm] a moment after the quarter of an hour under way has ended, by the wall clock. */
    private fun scheduleHealth() {
        val quarter = HealthSegments.MINUTES * 60_000
        val now = System.currentTimeMillis()
        context.getSystemService(AlarmManager::class.java).setWindow(AlarmManager.RTC, now - now % quarter + quarter + HEALTH_SETTLE_MS, HEALTH_WINDOW_MS, "health", healthAlarm, bridge.optionsHandler)
    }

    /** The phone gets a workout as soon as it is over, not with the next quarter (health LOGIKA §57). An image whose health app has none is followed for nothing, as with the faces. */
    private fun followWorkouts() {
        val over = object : ContentObserver(bridge.optionsHandler) {
            override fun onChange(selfChange: Boolean) = onOptions {
                workoutTurns.begin()
                sendHealth()
            }
        }
        synchronized(this) {
            if (closed) return
            try {
                context.contentResolver.registerContentObserver(bridge.health.workouts, false, over)
                workoutsObserver = over
            } catch (e: SecurityException) {
                Log.w(TAG, "Workouts not followed: ${e.javaClass.simpleName}")
            }
        }
    }

    /**
     * What the phone hasn't got of the health data, if both sides want them to go – the watch's "Dane o zdrowiu" and
     * the phone's word – and nothing sent before still waits for its answer, which brings the next: the workouts,
     * one after another, then the rest. On the options thread.
     */
    private fun sendHealth() {
        if (!healthMayGo()) return
        if (!nameWorkout()) sendSegments()
    }

    private fun healthMayGo(): Boolean {
        if (!healthWanted || !bridge.store.healthToPhone) return false
        // An answer that never came (a message lost with a link on its way down) doesn't hold the rest back for good
        return (healthSent == null && workoutSent == null) || SystemClock.elapsedRealtime() - healthSentAt >= HEALTH_ANSWER_MS
    }

    /** Names the next workout the phone hasn't got: it asks for all of it by that name ([sendBlob]). False when there is none to go now. */
    private fun nameWorkout(): Boolean {
        // One that was never answered
        workoutSent?.let { workoutTurns.notTaken(it.id) }
        letGoOfWorkout()
        val phone = phoneStatic
        if (!workouts || healthKinds and HealthKinds.WORKOUTS == 0 || phone == null) return false
        val workout = workoutTurns.next { bridge.health.workout(phone, healthKinds, it) } ?: return false
        val data = workout.data?.encodeToSend()
        if (data == null) {
            workoutTurns.notTaken(workout.id)
            return false
        }
        val sent = SentWorkout(++healthToken, workout.id, healthKinds, BlobAssembler.hash(data), data)
        healthSent = null
        workoutSent = sent
        healthSentAt = SystemClock.elapsedRealtime()
        workoutAwake.acquire(HEALTH_ANSWER_MS)
        if (!trySend(HealthWorkout(sent.token, sent.hash))) letGoOfWorkout()
        return true
    }

    /** No workout is on its way any more: answered, given up, or not to go after all. */
    private fun letGoOfWorkout() {
        workoutSent = null
        if (workoutAwake.isHeld) workoutAwake.release()
    }

    /** [pieces] of a workout the phone asked for, one at a time: whatever else there is to say to the phone goes in between. */
    private fun sendWorkout(workout: SentWorkout, pieces: List<BlobChunk>) {
        // No longer waited for
        if (workoutSent !== workout) return
        // Turned off meanwhile, on the watch or on the phone: the rest stays here
        if (!healthWanted || !bridge.store.healthToPhone || !trySend(pieces.first())) {
            letGoOfWorkout()
            return
        }
        healthSentAt = SystemClock.elapsedRealtime()
        if (pieces.size > 1) onOptions { sendWorkout(workout, pieces.drop(1)) }
    }

    /**
     * The quarters of an hour and the heart rate. One message for all there is to tell: a new kind of data joins it
     * and never gets a message or a time of its own (health LOGIKA §51).
     */
    private fun sendSegments() {
        if (!healthMayGo()) return
        val pending = phoneStatic?.let { bridge.health.pending(it, healthKinds, inParts = workouts, healthToken + 1) } ?: return
        if (pending.empty) {
            healthSent = null
            return
        }
        healthToken = pending.token
        healthSent = pending
        healthSentAt = SystemClock.elapsedRealtime()
        if (!trySend(pending)) healthSent = null
    }

    /** Nothing of any kind in the message. */
    private val HealthSegments.empty: Boolean get() = segments.isEmpty() && heart.isEmpty() && resting.isEmpty()

    /** Draws the picture asked for longest ago and answers with it; the next one waits for whatever else came meanwhile. */
    private fun drawNextPreview() {
        val next = previewsWanted.removeFirstOrNull() ?: return
        send(FacePreview(next.id.take(FaceLimits.TEXT), next.token, bridge.faces.preview(next.id, next.values)))
        if (previewsWanted.isNotEmpty()) onOptions(work = drawPreview)
    }

    /** Answers the [count] pictures asked for longest ago without one. */
    private fun dropPreviews(count: Int) {
        repeat(count) {
            val dropped = previewsWanted.removeFirstOrNull() ?: return
            send(FacePreview(dropped.id.take(FaceLimits.TEXT), dropped.token))
        }
    }

    /** The settings of the face the phone follows, to the phone; [force]: also when they are as it has them (what it asked for wasn't taken). */
    private fun sendStyle(force: Boolean) {
        val id = styleFollowed ?: return
        val style = (bridge.faces.style(id) ?: return).copy(answered = stylesAnswered)
        if (!force && style == sentStyle) return
        sentStyle = style
        try {
            send(style)
        } catch (e: IllegalArgumentException) {
            // More than a frame holds: the values of a face's settings come nowhere near it
            Log.w(TAG, "Face settings not sent: too large")
        }
    }

    /** Asks the watch's apps for their options. */
    private fun readOptions(): List<OptionValue> {
        val owners = HashMap<String, OptionsClient>()
        val options = buildList {
            // The apps' own, as they give them; a key two of them claim is the first one's
            bridge.optionSources.forEach { source ->
                source.get().forEach { option -> if (option.key !in OWN_OPTIONS && owners.putIfAbsent(option.key, source) == null) add(option) }
            }
            // The bridge's own: what the watch takes from the phone (Settings' "Telefon")
            add(OptionValue(OptionKeys.FROM_PHONE_NOTIFICATIONS, boolValue = bridge.store.notificationsFromPhone))
            add(OptionValue(OptionKeys.FROM_PHONE_MEDIA, boolValue = bridge.store.mediaFromPhone))
            add(OptionValue(OptionKeys.FROM_PHONE_TIME, boolValue = bridge.store.timeFromPhone))
            add(OptionValue(OptionKeys.FROM_PHONE_HEALTH, boolValue = bridge.store.healthToPhone))
        }
        optionOwners = owners
        return options
    }

    /** The phone changes an option: to whose it is, then the state as it is now – the changed one, or the old one for a change that wasn't taken. */
    private fun setOption(option: SetOption) = onOptions {
        when (option.key) {
            // As Settings' switches set them (owner, D80: from the phone too)
            OptionKeys.FROM_PHONE_NOTIFICATIONS -> option.boolValue?.let { bridge.setFlag(LinkContract.FLAG_NOTIFICATIONS, it) }
            OptionKeys.FROM_PHONE_MEDIA -> option.boolValue?.let { bridge.setFlag(LinkContract.FLAG_MEDIA, it) }
            OptionKeys.FROM_PHONE_TIME -> option.boolValue?.let { bridge.setFlag(LinkContract.FLAG_TIME, it) }
            OptionKeys.FROM_PHONE_HEALTH -> option.boolValue?.let { bridge.setFlag(LinkContract.FLAG_HEALTH, it) }
            else -> optionOwners[option.key]?.set(option)
        }
        sendOptions(force = true)
    }

    /**
     * An option changed on the watch: the phone gets the new state. What tells of a change is the apps' to say
     * ([OptionsClient.watch]); several at once – brightness and its mode – make one state. An app that doesn't
     * answer now (Settings starting again) is asked a few more times: without it nothing of its options would be
     * followed for the whole session, which lasts days (review).
     */
    private fun followOptions(attemptsLeft: Int) {
        val handler = bridge.optionsHandler
        val watched = bridge.optionSources.map { it.watch() }
        fun soon() {
            handler.removeCallbacks(optionsChanged)
            onOptions(OPTIONS_SETTLE_MS, optionsChanged)
        }
        val contents = object : ContentObserver(handler) {
            override fun onChange(selfChange: Boolean) = soon()
        }
        val broadcasts = object : BroadcastReceiver() {
            override fun onReceive(c: Context, intent: Intent) = soon()
        }
        synchronized(this) {
            if (closed) return
            unfollowOptions()
            val known = watched.filterNotNull()
            observer = contents
            known.flatMap { it.uris }.distinct().forEach { uri ->
                try {
                    context.contentResolver.registerContentObserver(uri, false, contents)
                } catch (e: SecurityException) {
                    // An address nobody has, or not for the bridge: the others are followed all the same (as in followFaces)
                    Log.w(TAG, "One option not followed: ${e.javaClass.simpleName}")
                }
            }
            val actions = known.flatMap { it.actions }.distinct()
            if (actions.isNotEmpty()) {
                // Android's own broadcasts
                ContextCompat.registerReceiver(context, broadcasts, IntentFilter().apply { actions.forEach(::addAction) }, null, handler, ContextCompat.RECEIVER_EXPORTED)
                optionReceiver = broadcasts
            }
        }
        // What changed while the apps were asked – between the session's first reading and this – is read now (review)
        soon()
        if (watched.any { it == null } && attemptsLeft > 1) onOptions(FOLLOW_RETRY_MS) { followOptions(attemptsLeft - 1) }
    }

    /**
     * A change of the faces is told on one address, the launcher's; several at once – a face starting – make one
     * state. A launcher without the faces (an older one in the image) leaves the watch without faces to tell of:
     * following an address nobody has is refused by Android, and must not end the bridge (review).
     */
    private fun followFaces() {
        val handler = bridge.optionsHandler
        val changed = object : ContentObserver(handler) {
            override fun onChange(selfChange: Boolean) {
                // The faces, and with them the settings the phone follows: a style set in the face's own editor, a face that just said what it has
                handler.removeCallbacks(facesChangedThenStyle)
                onOptions(OPTIONS_SETTLE_MS, facesChangedThenStyle)
            }
        }
        synchronized(this) {
            if (closed) return
            try {
                context.contentResolver.registerContentObserver(bridge.faces.uri, false, changed)
                facesObserver = changed
            } catch (e: SecurityException) {
                Log.w(TAG, "Faces not followed: ${e.javaClass.simpleName}")
            }
        }
    }

    /** Under the session's lock. */
    private fun unfollowOptions() {
        observer?.let { context.contentResolver.unregisterContentObserver(it) }
        observer = null
        optionReceiver?.let { context.unregisterReceiver(it) }
        optionReceiver = null
    }

    // ---- Sending, closing ----

    private fun send(message: Message, replyTo: Long = 0) {
        trySend(message, replyTo)
    }

    /** False when the message didn't leave the watch. */
    private fun trySend(message: Message, replyTo: Long = 0): Boolean {
        val channel = secure ?: return false
        return try {
            channel.send(Codec.frame(message, ids.incrementAndGet(), replyTo))
            true
        } catch (e: IOException) {
            Log.i(TAG, "Send failed: ${e.javaClass.simpleName}")
            false
        } catch (_: CryptoFailure) {
            // The session closed meanwhile (its cipher destroyed): a broadcast or a Settings change raced the close
            false
        }
    }

    fun close(): Unit = synchronized(this) {
        if (closed) return
        closed = true
        ready = false
        bridge.notifications.onSessionDown(sendNotification)
        bridge.dnd.sync.onSessionDown(sendNotification)
        bridge.media.onSessionDown(sendNotification)
        bridge.blobs.onSessionDown(sendNotification)
        context.getSystemService(AlarmManager::class.java).cancel(healthAlarm)
        if (workoutAwake.isHeld) workoutAwake.release()
        scope.cancel()
        // What the notifications handed over and the link never took
        outbox.close()
        while (true) bridge.notifications.onNotDelivered(outbox.tryReceive().getOrNull() ?: break)
        receivers.forEach { r ->
            try {
                context.unregisterReceiver(r)
            } catch (_: IllegalArgumentException) {
                // Gone already
            }
        }
        receivers = emptyList()
        unfollowOptions()
        facesObserver?.let { context.contentResolver.unregisterContentObserver(it) }
        facesObserver = null
        workoutsObserver?.let { context.contentResolver.unregisterContentObserver(it) }
        workoutsObserver = null
        // What of the options still waited to run
        bridge.optionsHandler.removeCallbacksAndMessages(this)
        secure?.close() ?: socket.close()
    }

    private fun localHello() = Negotiation.localHello(
        DeviceInfo(
            name = watchName(),
            manufacturer = Build.MANUFACTURER,
            model = Build.MODEL,
            system = "SecondOS",
            systemVersion = WatchPlatform.property("ro.secondos.version").ifEmpty { null },
            appVersion = BuildConfig.VERSION_NAME,
        ),
        WATCH_SERVICES,
    )

    private companion object {
        const val TAG = "WatchSession"
        const val HANDSHAKE_TIMEOUT_MS = 30_000L
    }
}
