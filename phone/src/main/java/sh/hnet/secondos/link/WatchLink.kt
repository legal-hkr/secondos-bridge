package sh.hnet.secondos.link

import android.Manifest
import android.annotation.SuppressLint
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothSocket
import android.companion.CompanionDeviceManager
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.os.BatteryManager
import android.os.SystemClock
import android.provider.Settings
import android.util.Log
import androidx.annotation.RequiresPermission
import androidx.core.content.ContextCompat
import java.io.IOException
import java.security.SecureRandom
import java.time.Instant
import java.time.ZoneId
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import sh.hnet.secondos.backup.WatchBackup
import sh.hnet.secondos.BuildConfig
import sh.hnet.secondos.compat.Platform
import sh.hnet.secondos.protocol.crypto.CryptoFailure
import sh.hnet.secondos.protocol.handshake.HandshakeRefused
import sh.hnet.secondos.protocol.handshake.PhoneHandshake
import sh.hnet.secondos.protocol.link.SecureChannel
import sh.hnet.secondos.protocol.link.StreamFrameChannel
import sh.hnet.secondos.protocol.wire.Agreement
import sh.hnet.secondos.protocol.wire.Codec
import sh.hnet.secondos.protocol.wire.DeviceInfo
import sh.hnet.secondos.protocol.wire.DeviceState
import sh.hnet.secondos.protocol.wire.Forget
import sh.hnet.secondos.protocol.wire.Frame
import sh.hnet.secondos.protocol.wire.Goodbye
import sh.hnet.secondos.protocol.wire.GoodbyeReason
import sh.hnet.secondos.health.HealthRelay
import sh.hnet.secondos.media.MediaRelay
import sh.hnet.secondos.notifications.NotificationRelay
import sh.hnet.secondos.notifications.PhoneDnd
import sh.hnet.secondos.protocol.wire.BlobChunk
import sh.hnet.secondos.protocol.wire.BlobRequest
import sh.hnet.secondos.protocol.wire.DismissNotification
import sh.hnet.secondos.protocol.wire.MediaCommand
import sh.hnet.secondos.protocol.wire.MediaWanted
import sh.hnet.secondos.protocol.wire.DndState
import sh.hnet.secondos.protocol.wire.FacePreview
import sh.hnet.secondos.protocol.wire.FacePreviewRequest
import sh.hnet.secondos.protocol.wire.FaceStyle
import sh.hnet.secondos.protocol.wire.FaceStyleRequest
import sh.hnet.secondos.protocol.wire.KeptStyles
import sh.hnet.secondos.protocol.wire.KeptStylesRequest
import sh.hnet.secondos.protocol.wire.KeptValue
import sh.hnet.secondos.protocol.wire.FacesState
import sh.hnet.secondos.protocol.wire.HealthSegments
import sh.hnet.secondos.protocol.wire.HealthWorkout
import sh.hnet.secondos.protocol.wire.Hello
import sh.hnet.secondos.protocol.wire.IconRequest
import sh.hnet.secondos.protocol.wire.NotificationsWanted
import sh.hnet.secondos.protocol.wire.RunAction
import sh.hnet.secondos.protocol.wire.Message
import sh.hnet.secondos.protocol.wire.Negotiation
import sh.hnet.secondos.protocol.wire.OptionKeys
import sh.hnet.secondos.protocol.wire.OptionValue
import sh.hnet.secondos.protocol.wire.OptionsState
import sh.hnet.secondos.protocol.wire.Ping
import sh.hnet.secondos.protocol.wire.Pong
import sh.hnet.secondos.protocol.wire.RefusalReason
import sh.hnet.secondos.protocol.wire.Service
import sh.hnet.secondos.protocol.wire.SetFace
import sh.hnet.secondos.protocol.wire.SetFaceStyle
import sh.hnet.secondos.protocol.wire.SetKeptStyle
import sh.hnet.secondos.protocol.wire.SetFaceVisible
import sh.hnet.secondos.protocol.wire.SetOption
import sh.hnet.secondos.protocol.wire.StyleValue
import sh.hnet.secondos.protocol.wire.TimeChanged
import sh.hnet.secondos.protocol.wire.TimeRequest
import sh.hnet.secondos.protocol.wire.TimeResponse
import sh.hnet.secondos.protocol.wire.Unsupported
import sh.hnet.secondos.protocol.wire.WatchTimeStatus
import java.util.concurrent.atomic.AtomicReference

/** The link's state as the watch's page shows it (SPEC §4.7.2). */
sealed interface LinkState {
    /** No watch added: the first run. */
    data object NoWatch : LinkState

    /** The watch is away: not found when tried; the phone waits for it in the background. */
    data object Away : LinkState

    data object Connecting : LinkState

    data object Connected : LinkState

    data object BluetoothOff : LinkState

    /** The nearby-devices permission was taken away. */
    data object NoPermission : LinkState

    /** No protocol version in common: [watchIsNewer] says which side to update. */
    data class Mismatch(val watchIsNewer: Boolean, val watchVersion: String?) : LinkState

    /** The watch forgot this phone (it said so, or refused the phone's keys). */
    data object Forgotten : LinkState
}

/** The services the phone speaks (stage 1, and the notifications of stage 2) (LOGIKA-2 §5). */
internal val PHONE_SERVICES = listOf(Service.CORE, Service.DEVICE, Service.TIME, Service.OPTIONS, Service.PAIRING, Service.NOTIFICATIONS, Service.MEDIA, Service.BLOBS, Service.FACES, Service.HEALTH)

/**
 * A report of the watch's options: its [number] among those this app got, when it came (elapsed real time), and
 * whether it is [fresh] – of the session that is up now. Without that the options are what a watch last said before
 * it went, or nothing yet: the link is up a moment before the watch's first report.
 */
data class OptionsReport(val number: Int, val at: Long, val fresh: Boolean = false)

/**
 * The link to the added watch (LOGIKA-2 §4–§6): connects while the system says the watch is near (or the app is on
 * screen), runs one encrypted session at a time, and keeps what the watch reports for the UI. One instance, in the
 * application.
 */
class WatchLink(
    private val context: Context,
    private val store: WatchStore,
    private val keys: KeyVault,
    private val notifications: NotificationRelay,
    private val dnd: PhoneDnd,
    private val media: MediaRelay,
    private val health: HealthRelay,
) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default + CoroutineExceptionHandler { _, e -> Log.e(TAG, "Unhandled", e) })
    private val random = SecureRandom()
    private val bluetooth: BluetoothAdapter? = context.getSystemService(BluetoothManager::class.java)?.adapter
    private val cdm: CompanionDeviceManager = context.getSystemService(CompanionDeviceManager::class.java)

    // Not known yet: the first thing done is an attempt to connect, or finding that there is nothing to try
    private val _state = MutableStateFlow<LinkState>(LinkState.Connecting)
    val state: StateFlow<LinkState> = _state.asStateFlow()

    val record: StateFlow<WatchRecord?> = store.watch.stateIn(scope, SharingStarted.Eagerly, null)

    private val _watchDevice = MutableStateFlow<DeviceState?>(null)

    /** The watch's battery and name as it last reported them, during this run of the app. */
    val watchDevice: StateFlow<DeviceState?> = _watchDevice.asStateFlow()

    private val _options = MutableStateFlow<List<OptionValue>>(emptyList())

    /** The watch's options as it last reported them (SPEC §4.12.2: kept on the watch, never stored here). */
    val options: StateFlow<List<OptionValue>> = _options.asStateFlow()

    private val _optionsReport = MutableStateFlow(OptionsReport(0, 0))

    private val _faces = MutableStateFlow<WatchFaces?>(null)

    private val _faceStyle = MutableStateFlow<WatchFaceStyle?>(null)

    /** The settings of the face the phone follows ([followFaceStyle]) as the watch last sent them; null until it has. */
    val faceStyle: StateFlow<WatchFaceStyle?> = _faceStyle.asStateFlow()

    private val _facePreviews = MutableStateFlow<Map<Int, String?>>(emptyMap())

    /**
     * The pictures of a face with options not applied, by the token [previewFace] gave: the picture's hash, to get
     * through [pictures], or null for one the watch couldn't draw. The ones answered last.
     */
    val facePreviews: StateFlow<Map<Int, String?>> = _facePreviews.asStateFlow()
    private val previewTokens = AtomicInteger()

    private val _facesSpoken = MutableStateFlow<Boolean?>(null)

    /**
     * Whether the watch speaks of its faces (an older SecondOS doesn't), as its last session agreed; null until a
     * session of this run of the app – or after the watch is forgotten – has said.
     */
    val facesSpoken: StateFlow<Boolean?> = _facesSpoken.asStateFlow()

    /** A choice among the faces and the session it was made in: it isn't for another one. */
    private class FaceRequest(val session: Session, val message: Message)

    private val _facesEdited = MutableStateFlow(false)

    /** Whether the watch takes editing of its faces from the phone (a SecondOS from before it speaks of faces without it), as its last session agreed. */
    val facesEdited: StateFlow<Boolean> = _facesEdited.asStateFlow()

    private val _faceStylesKept = MutableStateFlow(false)

    /** Whether the watch tells, and takes, the styles it keeps for its faces – for a backup of the watch; a SecondOS from before doesn't –, as its last session agreed. */
    val faceStylesKept: StateFlow<Boolean> = _faceStylesKept.asStateFlow()

    private val _keptStyles = MutableStateFlow<WatchKeptStyles?>(null)

    /** The styles the watch keeps for its faces, as it last named them in this session ([askKeptStyles], [setKeptStyle]); null until it has. */
    val keptStyles: StateFlow<WatchKeptStyles?> = _keptStyles.asStateFlow()
    private val keptTokens = AtomicInteger()

    /** The choices among the faces, leaving in the order they were made: one after another, they must not pass each other (review). */
    private val facesOut = Channel<FaceRequest>(Channel.UNLIMITED)

    /** The watch's faces as it last reported them; null until it has, in this run of the app. Their pictures come through [blobs]. */
    val faces: StateFlow<WatchFaces?> = _faces.asStateFlow()

    /** What the watch sends when asked: its options' lists of choices and their pictures, its faces' pictures. */
    val blobs = WatchBlobs { hash ->
        val current = session ?: return@WatchBlobs
        scope.launch {
            try {
                current.send(BlobRequest(hash))
            } catch (e: IOException) {
                // The link is going: asked again with the next session
            } catch (_: CryptoFailure) {
                // The session closed meanwhile
            }
        }
    }

    /** The faces' pictures, decoded for drawing. */
    val pictures = WatchPictures(blobs)

    /** A session began or ended: what [options] and [faces] hold is no longer, or not yet, what the watch says now. */
    private fun optionsStale() {
        _optionsReport.update { it.copy(fresh = false) }
        _faces.update { it?.copy(fresh = false) }
        _faceStyle.update { it?.copy(fresh = false) }
        // Counted by the session: whoever wants them asks again
        _keptStyles.value = null
    }

    /** Which report [options] came with, and when: a row that keeps a value of its own goes back to the watch's with each. */
    val optionsReport: StateFlow<OptionsReport> = _optionsReport.asStateFlow()

    private val _timeStatus = MutableStateFlow<WatchTimeStatus?>(null)
    val timeStatus: StateFlow<WatchTimeStatus?> = _timeStatus.asStateFlow()

    private val lifecycle = Mutex()
    private var loop: Job? = null
    @Volatile private var session: Session? = null

    /** Cuts the connection attempt under way: its blocking connect and reads end only by closing (review). */
    @Volatile private var abortAttempt: (() -> Unit)? = null

    /**
     * Direct attempts the loop may still make before it waits for the watch in the background (LOGIKA-6, D101). Given
     * by a reason to think the watch is here: the system reports it near, its page is on screen, the link just
     * dropped, Bluetooth came on, the app started. A direct attempt connects at once or is given up after half a
     * minute; the wait in the background is the Bluetooth stack's own, ended by it when the watch comes into range –
     * whatever the system says of the watch's presence, and however long it takes.
     */
    private val directLeft = AtomicInteger(1)

    /**
     * Something outside the loop gave a reason to try directly now – the system's report, the watch's page, Bluetooth
     * coming on: the loop's wait in the background, or its pause between attempts, is cut short for it.
     */
    private val hurry = AtomicBoolean()

    /** The watch's page came on screen: someone is looking, and waits for the link. */
    private val looked = AtomicBoolean()

    /** The system's last word on the watch being near: only its appearing is a reason to try, not the word repeated. */
    @Volatile private var near = false

    /** [wake] asks the running loop to look again: at [hurry], and at whether there is anything to try at all. */
    private val kicks = Channel<Unit>(Channel.CONFLATED)

    /** The attempt under way was cut short for such a look: no failure. */
    private val cut = AtomicBoolean()

    /** The attempt under way got as far as a connection to the watch. */
    @Volatile private var linkMade = false

    /** When the session under way came up – the watch authenticated, hello both ways; 0 for an attempt that hasn't got there. */
    @Volatile private var sessionUpAt = 0L

    /** A pairing runs (or hands its session over): the loop stays out of its way. */
    @Volatile internal var pairing = false

    /**
     * The watch refused this phone's keys (NOT_PAIRED). Unauthenticated, so only a hint (review, 17 Dec 2026): the card
     * shows, the keys and the association stay, and the next presence report or opening of the app tries again.
     */
    @Volatile private var refusedHint = false

    /** Forgetting runs: nothing starts meanwhile. */
    @Volatile private var forgetting = false

    init {
        val filter = IntentFilter(BluetoothAdapter.ACTION_STATE_CHANGED)
        ContextCompat.registerReceiver(context, object : BroadcastReceiver() {
            override fun onReceive(c: Context, intent: Intent) {
                // Bluetooth came on: the watch may well be here
                if (intent.getIntExtra(BluetoothAdapter.EXTRA_STATE, BluetoothAdapter.ERROR) == BluetoothAdapter.STATE_ON) {
                    directLeft.set(1)
                    hurry.set(true)
                }
                wake()
            }
        }, filter, ContextCompat.RECEIVER_NOT_EXPORTED)
        scope.launch { store.watch.collect { wake() } }
        scope.launch {
            for (request in facesOut) {
                // Made in a session that is gone: the next one starts with what the watch says, not with an old choice
                if (session !== request.session) continue
                try {
                    request.session.send(request.message)
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    // The link is going, or the session closed meanwhile: the faces show the watch's last word again
                    // with its next. Whatever it is must not end the sending for good (review)
                    Log.i(TAG, "Faces: not sent: ${e.javaClass.simpleName}")
                }
            }
        }
    }

    /** The system reports the watch near or gone (companion presence): near, a reason to try directly – the wait in the background doesn't depend on it. */
    fun onPresence(isNear: Boolean) {
        val appeared = isNear && !near
        near = isNear
        if (isNear) refusedHint = false
        // The system reports our own connection as the watch being near too – while it is being made, and after it
        // is gone: only a watch that appears while there is no connection, and the last attempt made none, is a
        // reason to try directly (review: the report of an attempt's own connection hurried the next one, without end)
        if (appeared && session == null && !linkMade) {
            directLeft.set(DIRECT_ATTEMPTS)
            hurry.set(true)
        }
        Log.i(TAG, "Watch ${if (isNear) "near" else "away"}")
        // A watch that appears may have been updated: a version mismatch is checked again, once, by a direct attempt.
        // Not for every report of it being near: the end of the attempt's own connection is one too, and the two
        // connected and parted every few seconds without end (review)
        if (appeared && _state.value is LinkState.Mismatch) {
            directLeft.set(1)
            _state.value = LinkState.Connecting
        }
        wake()
    }

    /** The watch's page came on screen: whoever looks at it wants the link now, so the loop tries directly. */
    fun onVisible(isVisible: Boolean) {
        if (isVisible) {
            refusedHint = false
            directLeft.set(DIRECT_ATTEMPTS)
            hurry.set(true)
            looked.set(true)
            wake()
        }
    }

    /**
     * Re-evaluates: starts the connection loop when it should run – whenever there is a watch to connect to –, sets
     * the idle state when it shouldn't, and has a running loop look again: its wait or its pause ends early when
     * there is a reason for a direct attempt ([hurry]), or nothing to try any more.
     */
    @SuppressLint("MissingPermission") // idleState() checks the nearby-devices permission before the loop starts
    fun wake() {
        scope.launch {
            lifecycle.withLock {
                if (session != null || pairing || forgetting) return@withLock
                val watch = store.current()
                val idle = idleState(watch)
                if (loop?.isActive == true) {
                    kicks.trySend(Unit)
                    return@withLock
                }
                if (idle != null) {
                    _state.value = idle
                    return@withLock
                }
                loop = scope.launch { connectLoop() }
            }
        }
    }

    /** Why there is nothing to try now, or null to try. */
    private fun idleState(watch: WatchRecord?): LinkState? = when {
        watch == null -> LinkState.NoWatch
        watch.forgottenByWatch || refusedHint -> LinkState.Forgotten
        !hasConnectPermission() -> LinkState.NoPermission
        bluetooth?.isEnabled != true -> LinkState.BluetoothOff
        (state.value as? LinkState.Mismatch) != null -> state.value
        else -> null
    }

    /**
     * Connects to the watch, again and again, for as long as there is one to connect to: directly while there is a
     * reason to think it is here, else waiting for it in the background. It never gives the watch up for the system
     * to bring back (LOGIKA-6: after a link dropped, one failed attempt left everything to the system's report).
     */
    @RequiresPermission(Manifest.permission.BLUETOOTH_CONNECT)
    private suspend fun connectLoop() {
        var backoff = FIRST_BACKOFF
        while (true) {
            val watch = store.current()
            idleState(watch)?.let { _state.value = it; return }
            // Before the attempts left are read: a reason given from here on is one for the wait that follows
            hurry.set(false)
            looked.set(false)
            val direct = directLeft.getAndUpdate { (it - 1).coerceAtLeast(0) } > 0
            _state.value = if (direct) LinkState.Connecting else LinkState.Away
            cut.set(false)
            linkMade = false
            sessionUpAt = 0
            val outcome = try {
                connectOnce(watch!!, background = !direct)
            } catch (e: CancellationException) {
                // The loop's own end is passed on. A step of the attempt that ran out of time is a failure like any
                // other: passed on too, it ended the loop for good, without a word (review)
                currentCoroutineContext().ensureActive()
                Log.i(TAG, "Connection failed: timed out")
                Outcome.FAILED
            } catch (e: HandshakeRefused) {
                Log.i(TAG, "Refused: ${e.reason}")
                if (e.reason == RefusalReason.NOT_PAIRED) Outcome.REFUSED else Outcome.FAILED
            } catch (e: Exception) {
                Log.i(TAG, "Connection failed: ${e.javaClass.simpleName}: ${e.message}")
                Outcome.FAILED
            }
            when (outcome) {
                Outcome.FORGOTTEN -> {
                    store.update { it.copy(forgottenByWatch = true) }
                    _state.value = LinkState.Forgotten
                    return
                }
                Outcome.REFUSED -> {
                    refusedHint = true
                    _state.value = LinkState.Forgotten
                    return
                }
                Outcome.MISMATCH -> return
                Outcome.ENDED, Outcome.FAILED -> {
                    val up = sessionUpAt
                    when {
                        // A session that lasted ended: the watch may still be here, so one direct attempt at once,
                        // then the wait. One that ended quickly, or never came up, counts as a failure (review)
                        outcome == Outcome.ENDED && up != 0L && SystemClock.elapsedRealtime() - up >= SHORT_SESSION_MS -> {
                            backoff = FIRST_BACKOFF
                            directLeft.set(1)
                        }
                        // Cut short for another look: no failure
                        cut.get() -> backoff = FIRST_BACKOFF
                        // A direct attempt found no watch, and it was the last: the wait in the background follows
                        // at once – that is the patient one, and while the loop pauses nothing listens for the watch
                        direct && outcome == Outcome.FAILED && !linkMade && directLeft.get() == 0 -> Unit
                        // Anything else is paused after, longer each time: a connection that is made and doesn't
                        // hold, or a wait the stack refuses, must not spin
                        else -> {
                            // A long pause is no connecting: said as it is, so that the phone tells of the missing link
                            if (backoff >= LONG_PAUSE_MS) _state.value = LinkState.Away
                            pause(backoff)
                            backoff = (backoff * 2).coerceAtMost(MAX_BACKOFF)
                        }
                    }
                }
            }
        }
    }

    /**
     * Waits before the next attempt. Having nothing left to try ends the wait early, and so does someone looking at
     * the watch's page; a reason to try directly does only when the last attempt made no connection – after one that
     * was made and didn't hold the pause is the point, and the system's report of that very connection no reason.
     */
    private suspend fun pause(ms: Long) {
        val held = linkMade
        suspend fun over() = idleState(store.current()) != null || looked.get() || (!held && hurry.get())
        // What came while the attempt ran: its kick is spent already
        if (over()) return
        withTimeoutOrNull(ms) {
            for (kick in kicks) if (over()) break
        }
    }

    private enum class Outcome { ENDED, FAILED, FORGOTTEN, REFUSED, MISMATCH }

    @RequiresPermission(Manifest.permission.BLUETOOTH_CONNECT)
    private suspend fun connectOnce(watch: WatchRecord, background: Boolean): Outcome {
        val adapter = bluetooth ?: throw IOException("No Bluetooth")
        val device = adapter.getRemoteDevice(watch.deviceAddress.uppercase())
        // Set from the I/O thread, read by forget()'s: atomics, not captured vars (review)
        val socket = AtomicReference<BluetoothSocket?>()
        val made = AtomicReference<GattLink?>()
        abortAttempt = { socket.get()?.close(); made.get()?.close() }
        try {
            val gatt = coroutineScope {
                // While the connection is waited for, [wake] may have the loop look again: with nothing left to try
                // (Bluetooth went off) the wait ends; so does the one in the background when there is a reason for a
                // direct attempt. A look that finds neither changes nothing
                val looking = launch {
                    for (kick in kicks) {
                        if (idleState(store.current()) != null || (background && hurry.get())) {
                            cut.set(true)
                            made.get()?.close()
                            break
                        }
                    }
                }
                try {
                    // Cut before the link was there to close: closed as it comes
                    GattLink.connect(context, device, background) { link ->
                        made.set(link)
                        if (cut.get()) link.close()
                    }
                } finally {
                    looking.cancel()
                }
            }
            linkMade = true
            if (background) {
                // The watch came into range: from here on as any attempt – and should this one fail, the next is direct
                _state.value = LinkState.Connecting
                directLeft.compareAndSet(0, 1)
            }
            ensureBond(context, device)
            val start = gatt.readStart()
            val open = gatt.openChannel(start.psm) { socket.set(it) }
            socket.set(open)
            // The handshake and Hello block on reads no cancellation reaches: a watchdog closes the channel (review)
            val watchdog = scope.launch {
                delay(HANDSHAKE_TIMEOUT_MS)
                Log.i(TAG, "Handshake timed out")
                open.close()
            }
            try {
                val channel = StreamFrameChannel(open.inputStream, open.outputStream) { open.close() }
                val secure = withContext(Dispatchers.IO) { PhoneHandshake.session(channel, keys.phoneKey(), watch.watchKey, random) }
                return runSession(secure, gatt, emptyList(), onAuthenticated = { watchdog.cancel() })
            } finally {
                watchdog.cancel()
            }
        } finally {
            abortAttempt = null
            socket.get()?.close()
            made.get()?.close()
        }
    }

    /**
     * Continues a session the pairing opened: the same channel, no second connection. Returns when the session ends;
     * the loop then takes over as for any dropped link.
     */
    @RequiresPermission(Manifest.permission.BLUETOOTH_CONNECT)
    internal suspend fun adoptPairedSession(secure: SecureChannel, gatt: GattLink, remoteHello: Hello) {
        lifecycle.withLock { loop?.cancel() }
        val result = runCatchingSession { runSession(secure, gatt, emptyList(), remoteHello, onStarted = { pairing = false }) }
        if (result == Outcome.FORGOTTEN) store.update { it.copy(forgottenByWatch = true) }
        gatt.close()
        // As after any session: the watch may still be here
        directLeft.set(1)
        wake()
    }

    private suspend fun runCatchingSession(block: suspend () -> Outcome): Outcome = try {
        block()
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        Log.i(TAG, "Session ended: ${e.javaClass.simpleName}: ${e.message}")
        Outcome.ENDED
    }

    /** One encrypted session: Hello both ways, then messages until the channel closes. */
    @RequiresPermission(Manifest.permission.BLUETOOTH_CONNECT)
    private suspend fun runSession(
        secure: SecureChannel,
        gatt: GattLink,
        pending: List<Frame>,
        helloAlready: Hello? = null,
        onStarted: () -> Unit = {},
        onAuthenticated: () -> Unit = {},
    ): Outcome {
        val current = Session(secure)
        session = current
        optionsStale()
        blobs.onSession()
        onStarted()
        // The connection under the channel is gone when the Bluetooth stack says so, whatever the channel's reader
        // has noticed by then: the session ends with it (LOGIKA-6)
        val linkGone = scope.launch {
            gatt.disconnected.await()
            current.cut()
        }
        try {
            val local = localHello()
            if (helloAlready == null) current.send(local)
            var remote = helloAlready
            val frames = ArrayDeque(pending)
            while (remote == null) {
                if (frames.isEmpty()) frames.addAll(withContext(Dispatchers.IO) { secure.receive() })
                val message = Codec.decode(frames.removeFirst())
                if (message is Hello) remote = message
            }
            var healthSpoken = false
            when (val agreement = Negotiation.agree(local, remote)) {
                is Agreement.Mismatch -> {
                    current.send(Goodbye(GoodbyeReason.VERSION.code))
                    _state.value = LinkState.Mismatch(watchIsNewer = agreement.peerIsNewer, watchVersion = remote.device?.systemVersion)
                    return Outcome.MISMATCH
                }
                is Agreement.Agreed -> {
                    _facesSpoken.value = agreement.has(Service.FACES)
                    _facesEdited.value = (agreement.services[Service.FACES.id] ?: 0) >= 2
                    _faceStylesKept.value = (agreement.services[Service.FACES.id] ?: 0) >= 3
                    healthSpoken = agreement.has(Service.HEALTH)
                }
            }
            onAuthenticated()
            onConnected(remote)
            gatt.setFast(false)
            current.send(phoneDeviceState())
            current.startPhoneEvents()
            // The watch hears whether the phone takes its health data, and sends none before (health LOGIKA §29)
            if (healthSpoken) health.onSession(current.sendMessage)
            while (true) {
                if (frames.isEmpty()) frames.addAll(withContext(Dispatchers.IO) { secure.receive() })
                val frame = frames.removeFirst()
                when (val result = handle(current, frame)) {
                    null -> Unit
                    else -> return result
                }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: CryptoFailure) {
            Log.w(TAG, "Session broken: bad message")
            return Outcome.ENDED
        } catch (e: IOException) {
            return Outcome.ENDED
        } finally {
            linkGone.cancel()
            current.close()
            if (session === current) session = null
            optionsStale()
            store.update { it.copy(lastSeen = System.currentTimeMillis()) }
            if (_state.value == LinkState.Connected) _state.value = LinkState.Connecting
        }
    }

    private suspend fun onConnected(hello: Hello) {
        val device = hello.device
        store.update {
            it.copy(
                name = device?.name ?: it.name,
                model = device?.model ?: it.model,
                manufacturer = device?.manufacturer ?: it.manufacturer,
                systemVersion = device?.systemVersion ?: it.systemVersion,
                lastSeen = System.currentTimeMillis(),
            )
        }
        sessionUpAt = SystemClock.elapsedRealtime()
        _state.value = LinkState.Connected
        Log.i(TAG, "Connected")
    }

    /** Handles one frame; a non-null result ends the session. */
    private suspend fun handle(session: Session, frame: Frame): Outcome? {
        when (val message = Codec.decode(frame)) {
            null -> session.send(Unsupported(frame.service, frame.type), replyTo = frame.id)
            is Ping -> session.send(Pong(message.nonce), replyTo = frame.id)
            is Goodbye -> return if (message.goodbyeReason == GoodbyeReason.FORGOTTEN) Outcome.FORGOTTEN else Outcome.ENDED
            is Forget -> return Outcome.FORGOTTEN
            is DeviceState -> {
                _watchDevice.value = message
                message.name?.let { name -> store.update { it.copy(name = name) } }
            }
            is TimeRequest -> {
                session.send(timeResponse(message.nonce), replyTo = frame.id)
                Log.i(TAG, "Time asked by the watch: answered")
            }
            is WatchTimeStatus -> _timeStatus.value = message
            is NotificationsWanted -> {
                notifications.onWanted(message.wanted, session.sendMessage)
                // The watch speaks the notification service: Do Not Disturb, part of it, is shared from here on
                dnd.onSession(session.sendMessage)
            }
            is DndState -> dnd.onRemote(message)
            is MediaWanted -> media.onWanted(message.wanted, session.sendMessage)
            is MediaCommand -> media.onCommand(message)
            is BlobRequest -> media.onBlobRequested(message.hash, session.sendMessage)
            is BlobChunk -> {
                blobs.onChunk(message)
                health.onChunk(message, session.sendMessage)
            }
            is HealthSegments -> health.onSegments(message, session.sendMessage)
            is HealthWorkout -> health.onWorkout(message, session.sendMessage)
            is DismissNotification -> notifications.onDismissed(message.key, message.postTime)
            is IconRequest -> notifications.onIconRequested(message.hash, session.sendMessage)
            is RunAction -> notifications.onRunAction(message, session.sendMessage)
            is FacesState -> _faces.value = WatchFaces(message.checked(), fresh = true)
            is FaceStyle -> _faceStyle.value = WatchFaceStyle(message.checked(), fresh = true)
            is KeptStyles -> _keptStyles.value = WatchKeptStyles(message.hash?.takeIf { HASH.matches(it) }, message.answered.coerceAtLeast(0), message.token)
            is FacePreview -> _facePreviews.update { known ->
                val hash = message.pictureHash?.takeIf { HASH.matches(it) }
                (known + (message.token to hash)).let { all -> if (all.size > PREVIEWS_KEPT) all.entries.drop(all.size - PREVIEWS_KEPT).associate { it.toPair() } else all }
            }
            is OptionsState -> {
                _options.value = message.options
                _optionsReport.update { OptionsReport(it.number + 1, SystemClock.elapsedRealtime(), fresh = true) }
                // What the record keeps of them: the name, and which watch this is (kept only as the watch writes one)
                val name = message.options.firstOrNull { it.key == OptionKeys.WATCH_NAME }?.stringValue
                val id = message.options.firstOrNull { it.key == OptionKeys.ABOUT_ID }?.stringValue?.let(WatchBackup::id)
                if (name != null || id != null) store.update { it.copy(name = name ?: it.name, watchId = id ?: it.watchId) }
            }
            else -> Unit
        }
        return null
    }

    /** Sends several changed options, one after another in their order; false when the link went before all had left. */
    suspend fun setOptions(changes: List<SetOption>): Boolean {
        val current = session ?: return false
        return try {
            changes.forEach { current.send(it) }
            true
        } catch (e: IOException) {
            Log.i(TAG, "Options not sent: ${e.javaClass.simpleName}")
            false
        } catch (_: CryptoFailure) {
            // The session closed meanwhile
            false
        }
    }

    /** Sends a changed option; the watch answers with its new state (SPEC §4.12.2). */
    fun setOption(key: String, boolValue: Boolean? = null, stringValue: String? = null, numberValue: Long? = null) {
        val current = session ?: return
        scope.launch {
            try {
                current.send(SetOption(key, boolValue, stringValue, numberValue))
            } catch (e: IOException) {
                // The link is going: the switch shows the watch's last value again with the next report
                Log.i(TAG, "Option not sent: ${e.javaClass.simpleName}")
            } catch (_: CryptoFailure) {
                // The session closed meanwhile
            }
        }
    }

    /**
     * Makes a face the current one on the watch; the watch answers with its faces, and again as the face starts
     * (LOGIKA-5 §8). The choice's number among this session's ([FacesState.answered] says when it is answered), or
     * null without a session.
     */
    fun setFace(id: String): Int? = sendFaces(SetFace(id))

    /** Shows a face in the watch's own picker or hides it; the watch answers with its faces. The choice's number, as [setFace]'s. */
    fun setFaceVisible(id: String, visible: Boolean): Int? = sendFaces(SetFaceVisible(id, visible))

    private fun sendFaces(message: Message): Int? {
        val current = session ?: return null
        val number = current.facesAsked.incrementAndGet()
        facesOut.trySend(FaceRequest(current, message))
        return number
    }

    /** Asks the watch for a face's settings and follows them for the rest of the session ([faceStyle]). */
    fun followFaceStyle(id: String) {
        val current = session ?: return
        // What is known of a face's settings is from an earlier asking: the answer to this one is the word to go by (review)
        _faceStyle.update { it?.copy(fresh = false) }
        facesOut.trySend(FaceRequest(current, FaceStyleRequest(id)))
    }

    /**
     * Changes settings of the face on the watch; the watch answers with the face's settings as they are then. The
     * change's number among this session's ([FaceStyle.answered] says when it is answered), or null without a session.
     */
    fun setFaceStyle(id: String, values: List<StyleValue>): Int? {
        val current = session ?: return null
        val number = current.stylesAsked.incrementAndGet()
        facesOut.trySend(FaceRequest(current, SetFaceStyle(id, values)))
        return number
    }

    /**
     * Asks the watch for the styles it keeps for its faces, for a backup of the watch; [keptStyles] answers under the
     * token given here (or a later one: what the watch says then is no older). Null without a session.
     */
    fun askKeptStyles(): Int? {
        val current = session ?: return null
        val token = keptTokens.incrementAndGet()
        facesOut.trySend(FaceRequest(current, KeptStylesRequest(token)))
        return token
    }

    /**
     * Gives the watch the style to keep for a face, as a backup has it ([values] empty: none); the watch answers with
     * the styles it keeps then. The number of this among the session's ([KeptStyles.answered] says when it is
     * answered), or null without a session.
     */
    fun setKeptStyle(id: String, values: List<KeptValue>): Int? {
        val current = session ?: return null
        val number = current.keptAsked.incrementAndGet()
        facesOut.trySend(FaceRequest(current, SetKeptStyle(id, values)))
        return number
    }

    /** Asks the watch for a picture of the face with [values] in place of its own, nothing applied; the token [facePreviews] answers under, or null without a session. */
    fun previewFace(id: String, values: List<StyleValue>): Int? {
        val current = session ?: return null
        val token = previewTokens.incrementAndGet()
        facesOut.trySend(FaceRequest(current, FacePreviewRequest(id, values, token)))
        return token
    }

    /**
     * Forgets the watch (SPEC §4.8): tells it when connected, then the keys, the pairing and the association go. The
     * app's own settings stay.
     */
    suspend fun forget() {
        forgetting = true
        try {
            lifecycle.withLock {
                session?.let { current ->
                    runCatchingSession { current.send(Forget()); Outcome.ENDED }
                    // The watch closes the channel once it has forgotten: closing first could drop the message unsent
                    // (owner's test, 17 Dec 2026: the watch went on showing "brak połączenia")
                    withTimeoutOrNull(FORGET_DELIVERY_MS) { current.ended.await() }
                    current.close()
                }
                // Nothing of the old link may write after the record is gone (review: a late lastSeen brought it back);
                // an attempt blocked in connect or the handshake is cut, or the join waited for its 30 s timeout (review)
                abortAttempt?.invoke()
                loop?.cancelAndJoin()
                loop = null
            }
            removeLocally()
        } finally {
            forgetting = false
        }
    }

    /** For the UI: forgetting runs in the link's scope, so a recreated screen doesn't cut it in half (review). */
    fun forgetThen(onDone: () -> Unit) {
        scope.launch {
            forget()
            withContext(Dispatchers.Main) { onDone() }
        }
    }

    /** The phone's side of forgetting, also when the watch forgot this phone first ("Dodaj ponownie", SPEC §4.7.4). */
    suspend fun removeLocally() {
        store.current()?.let { removeAssociation(it.associationId, it.address) }
        keys.reset()
        store.clear()
        refusedHint = false
        _watchDevice.value = null
        _options.value = emptyList()
        _faces.value = null
        _faceStyle.value = null
        _facePreviews.value = emptyMap()
        _facesSpoken.value = null
        _facesEdited.value = false
        _faceStylesKept.value = false
        _keptStyles.value = null
        blobs.clear()
        pictures.clear()
        _timeStatus.value = null
        _state.value = LinkState.NoWatch
    }

    /** The association was removed in the system's settings (SPEC §7): forgotten on the phone's side. */
    fun onAssociationRemoved(associationId: Int) {
        scope.launch {
            // A late event about an older association must not forget the current watch (review)
            if (store.current()?.associationId == associationId) forget()
        }
    }

    internal fun localHello() = Negotiation.localHello(
        DeviceInfo(
            name = phoneName(),
            manufacturer = android.os.Build.MANUFACTURER,
            model = android.os.Build.MODEL,
            system = "Android",
            systemVersion = android.os.Build.VERSION.RELEASE,
            appVersion = BuildConfig.VERSION_NAME,
        ),
        PHONE_SERVICES,
        systemMin = sh.hnet.secondos.Compatibility.MIN_SECONDOS,
        systemMax = sh.hnet.secondos.Compatibility.MAX_SECONDOS,
    )

    private fun phoneName(): String = Settings.Global.getString(context.contentResolver, Settings.Global.DEVICE_NAME) ?: android.os.Build.MODEL

    private val deviceRevision = AtomicLong()

    private fun phoneDeviceState(): DeviceState {
        val battery = context.getSystemService(BatteryManager::class.java)
        val level = battery.getIntProperty(BatteryManager.BATTERY_PROPERTY_CAPACITY).takeIf { it in 0..100 }
        return DeviceState(deviceRevision.incrementAndGet(), level, battery.isCharging, phoneName())
    }

    /** The phone's time and zone: the zone's identifier, its offset now and its next change (LOGIKA-1 §6). */
    private fun timeResponse(nonce: Long): TimeResponse {
        val now = Instant.now()
        val zone = ZoneId.systemDefault()
        val rules = zone.rules
        val next = rules.nextTransition(now)
        return TimeResponse(
            nonce = nonce,
            utcMillis = now.toEpochMilli(),
            zoneId = zone.id,
            offsetMillis = rules.getOffset(now).totalSeconds * 1000,
            nextTransitionUtcMillis = next?.instant?.toEpochMilli(),
            nextOffsetMillis = next?.offsetAfter?.totalSeconds?.times(1000),
        )
    }

    /** Undoes an association: presence, the pairing, the association itself; each may be gone already. */
    @SuppressLint("MissingPermission") // removeBond needs BLUETOOTH_CONNECT; without it the pairing stays, as before Android 16
    internal fun removeAssociation(associationId: Int, address: String) {
        try {
            Platform.stopObservingPresence(cdm, associationId, address)
        } catch (_: Exception) {
            // Not observed, or the association is gone
        }
        try {
            Platform.removeBond(cdm, associationId)
        } catch (_: SecurityException) {
            // The nearby-devices permission was taken away
        }
        try {
            cdm.disassociate(associationId)
        } catch (_: Exception) {
            // Removed already (in the system's settings)
        }
    }

    private fun hasConnectPermission() = ContextCompat.checkSelfPermission(context, Manifest.permission.BLUETOOTH_CONNECT) == PackageManager.PERMISSION_GRANTED

    /** One encrypted session's sending side and the phone's events it forwards while it lasts. */
    private inner class Session(private val secure: SecureChannel) {
        private val ids = AtomicLong()

        /** How many choices among the faces were made in this session: the watch counts those it took the same way. */
        val facesAsked = AtomicInteger()

        /** And how many changes of a face's settings. */
        val stylesAsked = AtomicInteger()

        /** The styles given for the watch to keep in this session, counted as the watch counts them ([KeptStyles.answered]). */
        val keptAsked = AtomicInteger()
        private var receivers = emptyList<BroadcastReceiver>()
        private var lastBattery: Pair<Int?, Boolean>? = null

        /** Completes when the session ends (the watch closed the channel, or this side did). */
        val ended = CompletableDeferred<Unit>()

        suspend fun send(message: Message, replyTo: Long = 0) = withContext(Dispatchers.IO) {
            secure.send(Codec.frame(message, ids.incrementAndGet(), replyTo))
        }

        /** The same function object for the whole session: the notifications know their session by it. */
        val sendMessage: suspend (Message) -> Unit = { send(it) }

        fun startPhoneEvents() {
            val time = receiver { intent ->
                send(TimeChanged(zoneChanged = intent.action == Intent.ACTION_TIMEZONE_CHANGED))
            }
            ContextCompat.registerReceiver(
                context,
                time,
                IntentFilter().apply {
                    addAction(Intent.ACTION_TIME_CHANGED)
                    addAction(Intent.ACTION_TIMEZONE_CHANGED)
                },
                ContextCompat.RECEIVER_NOT_EXPORTED,
            )
            val battery = receiver {
                val state = phoneDeviceState()
                val key = state.batteryLevel to (state.charging == true)
                if (key != lastBattery) {
                    lastBattery = key
                    send(state)
                }
            }
            ContextCompat.registerReceiver(context, battery, IntentFilter(Intent.ACTION_BATTERY_CHANGED), ContextCompat.RECEIVER_NOT_EXPORTED)
            receivers = listOf(time, battery)
        }

        private fun receiver(action: suspend (Intent) -> Unit) = object : BroadcastReceiver() {
            override fun onReceive(c: Context, intent: Intent) {
                scope.launch {
                    try {
                        action(intent)
                    } catch (_: IOException) {
                        // The session is ending; its reader notices
                    } catch (_: CryptoFailure) {
                        // Closed meanwhile (its cipher destroyed): a broadcast raced the close (review)
                    }
                }
            }
        }

        /** Cuts the channel under the session: its reader ends the session, as when the watch closed it. */
        fun cut() = secure.close()

        fun close() {
            receivers.forEach { context.unregisterQuietly(it) }
            receivers = emptyList()
            notifications.onSessionEnded(sendMessage)
            dnd.onSessionEnded(sendMessage)
            media.onSessionEnded(sendMessage)
            health.onSessionEnded(sendMessage)
            secure.close()
            ended.complete(Unit)
        }
    }

    companion object {
        private const val TAG = "WatchLink"
        private val HASH = Regex("[0-9a-f]{64}")

        /** As many answers about pictures of options not applied as a page of them needs, and more. */
        private const val PREVIEWS_KEPT = 64
        private const val HANDSHAKE_TIMEOUT_MS = 30_000L
        private const val SHORT_SESSION_MS = 10_000L
        private const val FORGET_DELIVERY_MS = 3_000L
        private const val FIRST_BACKOFF = 1_000L
        private const val MAX_BACKOFF = 60_000L

        /** A pause from which on the loop no longer counts as connecting: several attempts failed in a row. */
        private const val LONG_PAUSE_MS = 8_000L

        /** Direct attempts for a watch reported near, or looked at: a second one for a first that failed at once, as they sometimes do. */
        private const val DIRECT_ATTEMPTS = 2
    }
}
