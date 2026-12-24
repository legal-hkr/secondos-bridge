package sh.hnet.watch.bridge

import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothSocket
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.net.Uri
import android.os.Bundle
import android.os.Handler
import android.os.HandlerThread
import android.os.SystemClock
import android.util.Log
import androidx.core.content.ContextCompat
import androidx.core.net.toUri
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import sh.hnet.secondos.protocol.crypto.KeyPair
import sh.hnet.secondos.protocol.handshake.CodeAttempt
import sh.hnet.secondos.protocol.handshake.WatchPairingState
import sh.hnet.secondos.protocol.pairing.AdvertData
import sh.hnet.secondos.protocol.pairing.BridgeUuids
import sh.hnet.secondos.protocol.pairing.NumericCode
import sh.hnet.secondos.protocol.pairing.QrPayload
import sh.hnet.secondos.protocol.pairing.StartInfo
import sh.hnet.secondos.protocol.wire.Versions
import sh.hnet.watch.bridge.system.Peripheral
import sh.hnet.watch.bridge.system.WatchPlatform
import java.security.SecureRandom
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.isActive
import java.util.concurrent.ConcurrentHashMap

/**
 * The bridge (LOGIKA-2): the watch's side of the phone link, one instance in the persistent process. It keeps the
 * peripheral up while Bluetooth is on, advertises while no phone is connected (paired: for the phone to find it;
 * pairing: the QR code's tag), runs one authenticated session at a time, and answers Settings through
 * [LinkProvider]. Pairing state changes under [lock] (review, 17 Dec 2026: binder, I/O and coroutine threads meet here).
 */
class Bridge(internal val context: Context) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default + CoroutineExceptionHandler { _, e -> Log.e(TAG, "Unhandled", e) })
    private val random = SecureRandom()
    private val adapter: BluetoothAdapter? = context.getSystemService(BluetoothManager::class.java)?.adapter
    private val lock = Any()
    val store = PhoneStore(context)
    val keys = KeyVault(context)
    /** The watch's options, where they are kept: Settings' and the launcher's (LOGIKA-5). */
    val optionSources = listOf(OptionsClient(context, "sh.hnet.watch.settings.options"), OptionsClient(context, "sh.hnet.watch.launcher.options"))

    /** The watch's faces, where they are kept: the launcher (LOGIKA-5 §8). */
    val faces = FacesClient(context)

    /** What the watch measured, kept by the health app, on its way to the phone. */
    val health = HealthClient(context)

    /** Where the options are read when one changes: the apps answer in their own time, not on the main thread. */
    val optionsHandler = Handler(HandlerThread("options").apply { start() }.looper)
    val blobs = PhoneBlobs(context)
    val notifications = PhoneNotifications(context, store, blobs)
    val dnd = WatchDnd(context, store)
    val media = PhoneMedia(context, store, blobs, notifications::appIcon).also { media ->
        notifications.onIconKept = media::onIcon
        blobs.onArrived = { hash ->
            media.onBlob(hash)
            notifications.onBlob(hash)
        }
    }
    private val peripheral = Peripheral(context, BridgeUuids.SERVICE, BridgeUuids.START, object : Peripheral.Listener {
        override fun startValue(psm: Int) = StartInfo(Versions.CORE, psm).encode()
        override fun onChannel(socket: BluetoothSocket) = accept(socket)

        // The connection is gone, whatever a channel's reader has noticed by then: the sessions on it end – and with
        // the paired one ended, the watch advertises again for the phone to find it (LOGIKA-6)
        override fun onDisconnected(address: String) {
            session?.takeIf { it.address == address }?.close()
            unauthenticated.filter { it.address == address }.forEach { it.close() }
            // A connection that became no session leaves the advertising to the stack, which starts it again by
            // itself and tells nobody when that fails: asked for again here, so that the watch can be found (review)
            if (session == null) updateAdvertising()
        }

        override fun onAdvertising(started: Boolean) = onAdvertisingResult(started)
    })

    // ---- What Settings reads (LinkContract) ----

    /** The authenticated session, past Hello; a new connection replaces it only once it is authenticated itself. */
    @Volatile var session: WatchSession? = null
        private set

    /** Channels not yet authenticated: a few at most, so nobody can flood the watch with handshakes. */
    private val preAuth = AtomicInteger()

    /** Sessions still in their handshake: a forget waits for them before the bond goes (review). */
    private val unauthenticated: MutableSet<WatchSession> = ConcurrentHashMap.newKeySet()

    /** The phone's battery as it last reported it; null while not connected. */
    @Volatile var phoneBattery: Pair<Int?, Boolean>? = null

    /** A version mismatch with the phone: [LinkContract.MISMATCH] and the release it names. */
    @Volatile var mismatch: Pair<Int, String?>? = null

    // ---- Pairing (LOGIKA-2 §3) ----

    private class Offer(val qr: QrPayload, val code: String, val expiresAt: Long) {
        /** Attempts of the typed code not yet taken; each is taken before the code is checked. */
        var attemptsLeft = MAX_ATTEMPTS

        /** The one device whose pairing request is accepted without a dialog for this offer (D49). */
        var bondAddress: String? = null
    }

    private var offer: Offer? = null
    private var pairingInFlight = false
    @Volatile private var pairingUi = LinkContract.PAIRING_NONE
    @Volatile private var pairingFailures = 0
    @Volatile private var lastKeepAlive = 0L
    private var pairingJob: Job? = null
    private var slowAdvertising: Job? = null
    private var advertisingRetry: Job? = null
    private var advertisingPause = ADVERTISING_RETRY_MS

    val pairingState = object : WatchPairingState {
        override val staticKey: KeyPair get() = keys.watchKey()
        override val phoneStatic: ByteArray? get() = store.phoneKey
        override val qrOffer: QrPayload? get() = synchronized(lock) { offer?.qr }

        override fun beginPairing(): Boolean = synchronized(lock) {
            // With no code shown nobody else is pairing: the handshake then says that the code isn't valid any more
            if (pairingInFlight) false else true.also { pairingInFlight = true }
        }

        override fun endPairing() = synchronized(lock) { pairingInFlight = false }

        override fun reserveCodeAttempt(): CodeAttempt? = synchronized(lock) {
            val current = offer ?: return null
            if (current.attemptsLeft <= 0) return null
            current.attemptsLeft--
            object : CodeAttempt {
                override val code = current.code

                override fun failed(): Int = synchronized(lock) {
                    // The attempt was taken already; out of attempts, the watch shows a new code (SPEC §3.2.2: silently)
                    if (current.attemptsLeft <= 0 && offer === current) newOfferLocked(keepBond = true)
                    current.attemptsLeft
                }
            }
        }
    }

    private val receiver = object : BroadcastReceiver() {
        override fun onReceive(c: Context, intent: Intent) {
            if (intent.action == BluetoothAdapter.ACTION_STATE_CHANGED) onBluetoothState(intent.getIntExtra(BluetoothAdapter.EXTRA_STATE, BluetoothAdapter.ERROR))
        }
    }

    fun start() {
        // A new process: whoever follows the state reads it again (the launcher's "phone not connected")
        changed()
        ContextCompat.registerReceiver(context, receiver, IntentFilter(BluetoothAdapter.ACTION_STATE_CHANGED), ContextCompat.RECEIVER_EXPORTED)
        dnd.start()
        // A device bonded for a pairing that never finished (the process stopped meanwhile) loses its bond
        store.pendingBond?.let { pending -> if (pending != store.phoneAddress) removeBond(pending) }
        store.pendingBond = null
        if (adapter?.isEnabled == true) onBluetoothState(BluetoothAdapter.STATE_ON)
    }

    private var restartingForIo = false
    private var opening: Job? = null

    private fun onBluetoothState(state: Int) {
        val adapter = adapter ?: return
        when (state) {
            BluetoothAdapter.STATE_ON -> {
                // D49 A: the watch pairs LE "without a code"; the stack stores it and applies it after a restart. Done
                // once: the value is read from a cache the stack fills asynchronously, and must not restart it again.
                if (!store.ioCapabilitySet) {
                    store.ioCapabilitySet = true
                    if (!WatchPlatform.leIoCapabilityIsNone(adapter) && WatchPlatform.setLeIoCapabilityNone(adapter)) {
                        Log.i(TAG, "LE I/O capability set to none: restarting Bluetooth")
                        restartingForIo = true
                        WatchPlatform.disable(adapter)
                        return
                    }
                }
                openPeripheral()
            }
            BluetoothAdapter.STATE_OFF -> {
                opening?.cancel()
                peripheral.close()
                session?.close()
                if (restartingForIo) {
                    restartingForIo = false
                    WatchPlatform.enable(adapter)
                }
            }
            BluetoothAdapter.STATE_TURNING_OFF -> {
                opening?.cancel()
                peripheral.close()
            }
        }
    }

    /** Opens the GATT service and the channel, again with a growing pause while Bluetooth is on and they fail (review). */
    private fun openPeripheral() {
        opening?.cancel()
        opening = scope.launch {
            var pause = 1_000L
            while (adapter?.isEnabled == true) {
                if (peripheral.open()) {
                    updateAdvertising()
                    return@launch
                }
                Log.w(TAG, "Peripheral not ready; again in $pause ms")
                delay(pause)
                pause = (pause * 2).coerceAtMost(30_000)
            }
        }
    }

    /**
     * Advertising follows the state: none while a phone is connected or with no phone and no pairing; for a paired
     * phone for as long as it isn't connected – quickly for the first minute after the link drops, when the phone
     * tries at once, then about every second, which is how the phone finds the watch after a longer time apart
     * (owner, 20 Dec 2026: the link comes back at once as it is, and the slower pace is enough). One at a time
     * (review: called from the binder, I/O and coroutine threads, the slow switch could outlive the state it was for).
     */
    fun updateAdvertising(): Unit = synchronized(advertisingLock) {
        slowAdvertising?.cancel()
        slowAdvertising = null
        advertisingRetry?.cancel()
        advertisingRetry = null
        val pairing = synchronized(lock) { offer }
        Log.i(TAG, "Advertising: " + when {
            session != null -> "none (connected)"
            pairing != null -> "pairing"
            store.phoneKey != null -> "paired"
            else -> "none"
        })
        when {
            session != null -> peripheral.stopAdvertising()
            pairing != null -> peripheral.advertise(AdvertData(true, pairing.qr.tag).encode(), fast = true)
            store.phoneKey != null -> {
                peripheral.advertise(AdvertData(false, null).encode(), fast = true)
                slowAdvertising = scope.launch {
                    delay(FAST_ADVERTISING_MS)
                    synchronized(advertisingLock) {
                        // Cancelled while waiting for the lock: a newer state decided already (review)
                        if (isActive && session == null && synchronized(lock) { offer } == null && store.phoneKey != null) {
                            // A start that fails is tried again from the top (onAdvertisingResult): never left silent
                            peripheral.advertise(AdvertData(false, null).encode(), fast = false)
                        }
                    }
                }
            }
            else -> peripheral.stopAdvertising()
        }
    }

    /**
     * Advertising started, or didn't. A watch that doesn't advertise can't be found by its phone, and nothing else
     * would start it again: it is tried again, after a growing pause, for whatever the state asks then.
     */
    private fun onAdvertisingResult(started: Boolean): Unit = synchronized(advertisingLock) {
        advertisingRetry?.cancel()
        advertisingRetry = null
        if (started) {
            advertisingPause = ADVERTISING_RETRY_MS
            return
        }
        val pause = advertisingPause
        advertisingPause = (pause * 2).coerceAtMost(ADVERTISING_RETRY_MAX_MS)
        Log.w(TAG, "Advertising again in $pause ms")
        advertisingRetry = scope.launch {
            delay(pause)
            // Cancelled meanwhile: a newer state decided already
            if (isActive) updateAdvertising()
        }
    }

    private val advertisingLock = Any()

    /**
     * A phone opened the channel. The running session stays until the new one is authenticated (review: any app on
     * the paired phone, or a replayed handshake, could otherwise cut it); then the new one replaces it.
     */
    private fun accept(socket: BluetoothSocket) {
        if (preAuth.incrementAndGet() > MAX_PRE_AUTH) {
            preAuth.decrementAndGet()
            Log.w(TAG, "Too many unauthenticated channels: one closed")
            socket.close()
            return
        }
        scope.launch(Dispatchers.IO) {
            val current = WatchSession(this@Bridge, socket)
            unauthenticated.add(current)
            var counted = true
            try {
                current.run(onAuthenticated = {
                    preAuth.decrementAndGet()
                    counted = false
                    // The phone forgotten during the handshake (review): this session doesn't count. The check and the
                    // switch under one lock, which forget() takes too (review: a forget between them missed this session)
                    val previous: WatchSession?
                    val stillPaired = synchronized(lock) {
                        (store.phoneKey?.contentEquals(current.phoneStatic) == true).also { ok ->
                            unauthenticated.remove(current)
                            previous = session.takeIf { ok }
                            if (ok) session = current
                        }
                    }
                    if (stillPaired) {
                        // Whether the stack names the device the same on the channel and on the connection: only then does the connection's end reach this session
                        Log.i(TAG, "Session on a connected device: ${peripheral.isConnected(current.address)}")
                        if (previous !== current) previous?.close()
                        updateAdvertising()
                        changed()
                    }
                    stillPaired
                })
            } finally {
                unauthenticated.remove(current)
                if (counted) preAuth.decrementAndGet()
                // Check and clear under the lock (review: a session ending as the next one came in cleared the new one)
                val wasCurrent = synchronized(lock) {
                    (session === current).also { if (it) session = null }
                }
                if (wasCurrent) {
                    phoneBattery = null
                    // Not after a forget that raced the end (review: it wrote lastSeen back)
                    synchronized(lock) { if (store.phoneKey?.contentEquals(current.phoneStatic) == true) store.lastSeen = System.currentTimeMillis() }
                    updateAdvertising()
                }
                changed()
            }
        }
    }

    // ---- Pairing, for Settings ----

    /** The pairing screen opens: a new code (watch SPEC §3.2.2); null with a phone already (one phone at a time). */
    fun startPairing(): Bundle? {
        if (store.phoneKey != null) return null
        val stray = synchronized(lock) {
            lastKeepAlive = SystemClock.elapsedRealtime()
            // Opened again while a phone is being paired: that pairing goes on, and the screen shows it
            if (offer != null && pairingUnderWay()) return state()
            offer?.bondAddress.also { newOfferLocked() }
        }
        // Whoever bonded for the code before has no use for the bond: nobody else would know of it
        stray?.let(::removeBond)
        pairingJob?.cancel()
        pairingJob = scope.launch {
            while (true) {
                delay(10_000)
                val current = synchronized(lock) { offer } ?: break
                // Settings went quiet (its screen closed without saying so, or with a pairing under way): pairing ends
                if (SystemClock.elapsedRealtime() - lastKeepAlive > KEEP_ALIVE_MS && endPairingScreen()) break
                if (System.currentTimeMillis() > current.expiresAt) synchronized(lock) { if (offer === current && !pairingUnderWay()) newOfferLocked(keepBond = true) }
            }
        }
        return state()
    }

    fun keepPairing() {
        lastKeepAlive = SystemClock.elapsedRealtime()
    }

    /**
     * The pairing screen closed. A pairing under way is left to finish (review: closing it during "Łączenie…" removed
     * the new phone's bond); the offer ends soon after it, should it fail.
     */
    fun stopPairing() {
        if (!endPairingScreen()) lastKeepAlive = 0
    }

    /** A phone is in its handshake, or past it and being set up; neither lasts longer than the handshake's time limit. Under [lock]. */
    private fun pairingUnderWay(): Boolean = pairingInFlight || pairingUi == LinkContract.PAIRING_CONNECTING

    /** Ends the offer and all that came with it; false, and nothing changed, while a pairing is under way. */
    private fun endPairingScreen(): Boolean {
        val stray = synchronized(lock) {
            if (pairingUnderWay()) return false
            val bond = offer?.bondAddress
            offer = null
            bond
        }
        pairingJob?.cancel()
        pairingJob = null
        if (pairingUi != LinkContract.PAIRING_CONNECTED) pairingUi = LinkContract.PAIRING_NONE
        if (stray != null && stray != store.phoneAddress) removeBond(stray)
        store.pendingBond = null
        updateAdvertising()
        changed()
        return true
    }

    /**
     * Settings asks whether to accept a pairing request without a dialog (D49): only while the pairing screen is open,
     * only for a device connected to our GATT service over LE, and only for the first such device of this code (review).
     */
    fun claimPairingBond(address: String): Boolean = synchronized(lock) {
        val current = offer ?: return false
        if (!peripheral.isConnected(address)) return false
        val bond = current.bondAddress
        when {
            bond == null -> {
                current.bondAddress = address
                store.pendingBond = address
                true
            }
            else -> bond == address
        }
    }

    /**
     * A new code. [keepBond]: the phone bonded for the old one may type the new one on the same bond (review: dropping
     * it here left the bond on the watch for good, as the screen's end no longer knew it).
     */
    private fun newOfferLocked(keepBond: Boolean = false) {
        val bond = offer?.bondAddress?.takeIf { keepBond }
        offer = Offer(
            QrPayload.create(keys.watchKey().publicKey, Versions.CORE, Versions.PROTOCOL_MIN, Versions.PROTOCOL_MAX, random),
            NumericCode.generate(random),
            System.currentTimeMillis() + OFFER_LIFETIME_MS,
        ).also { it.bondAddress = bond }
        pairingUi = LinkContract.PAIRING_SHOWING
        scope.launch {
            updateAdvertising()
            changed()
        }
    }

    /** The pairing handshake is through: the phone is being set up. */
    fun onPairingConnecting() {
        pairingUi = LinkContract.PAIRING_CONNECTING
        changed()
    }

    /** The code's secret was used and failed, or the set-up after the handshake broke: a new code (the phone says why). */
    fun onPairingFailed() {
        synchronized(lock) {
            if (offer == null) return
            pairingFailures++
            val stray = offer?.bondAddress
            newOfferLocked()
            if (stray != null) scope.launch { removeBond(stray) }
        }
    }

    /**
     * Commits a pairing (review: compare and set): only while the offer it paired with is still the one shown and the
     * watch still has no phone. False: the pairing is refused (a new code came, or another phone won).
     */
    fun commitPairing(token: Any?, phoneKey: ByteArray, address: String, name: String?): Boolean {
        synchronized(lock) {
            val current = offer ?: return false
            val ours = token === current.qr || (token is CodeAttempt && token.code == current.code)
            if (!ours || store.phoneKey != null) return false
            store.phoneKey = phoneKey
            store.phoneAddress = address
            store.phoneName = name
            store.removedOnPhone = false
            store.lastSeen = System.currentTimeMillis()
            store.pendingBond = null
            mismatch = null
            // From now on the phone sets the time (owner: after pairing the phone sets the rest): a time set by hand
            // before had switched "Automatycznie" off, and Android takes the phone's time only with it on
            if (store.timeFromPhone) android.provider.Settings.Global.putInt(context.contentResolver, android.provider.Settings.Global.AUTO_TIME, 1)
            val stray = current.bondAddress?.takeIf { it != address }
            offer = null
            pairingUi = LinkContract.PAIRING_CONNECTED
            if (stray != null) scope.launch { removeBond(stray) }
        }
        pairingJob?.cancel()
        changed()
        return true
    }

    private fun removeBond(address: String) {
        adapter?.getRemoteDevice(address)?.let { WatchPlatform.removeBond(it) }
    }

    // ---- Forgetting (LOGIKA-2 §6) ----

    /** "Zapomnij" on the watch: tells the phone when connected, then the keys and the bond go. */
    fun forget() {
        // The watch forgets at once (Settings shows it unpaired); a session authenticating meanwhile is refused and
        // tells the phone itself. Read under the lock that clears the phone (review).
        val current: WatchSession?
        val handshaking: List<WatchSession>
        synchronized(lock) {
            current = session
            handshaking = unauthenticated.toList()
        }
        val address = clearPhone(removedOnPhone = false)
        scope.launch(Dispatchers.IO) {
            // The phone is told and closes the channel; only then the bond goes, which cuts the link (owner's test,
            // 17 Dec 2026: removed at once, the Forget never left and the phone saw a lost connection)
            current?.forgetAndWait()
            handshaking.forEach { it.awaitEnd() }
            address?.let { removeBondOrLater(it) }
            updateAdvertising()
        }
    }

    /** With Bluetooth off the bond can't go now: the next start removes it (review). */
    private fun removeBondOrLater(address: String) {
        val device = adapter?.getRemoteDevice(address)
        if (device == null || !WatchPlatform.removeBond(device)) store.pendingBond = address
    }

    /** The phone forgot this watch (it said so over the authenticated channel, and closes it). */
    fun forgetLocally(removedOnPhone: Boolean) {
        clearPhone(removedOnPhone)?.let(::removeBond)
        updateAdvertising()
    }

    /** The phone's record, keys and state go; the phone's address, for its bond. */
    private fun clearPhone(removedOnPhone: Boolean): String? {
        val address = synchronized(lock) {
            store.phoneAddress.also {
                store.clearPhone(removedOnPhone)
                keys.reset()
            }
        }
        mismatch = null
        phoneBattery = null
        pairingUi = LinkContract.PAIRING_NONE
        notifications.onForgotten()
        media.onForgotten()
        blobs.onForgotten()
        changed()
        return address
    }

    // ---- Settings' view ----

    fun state(): Bundle = Bundle().apply {
        putBoolean(LinkContract.PAIRED, store.phoneKey != null)
        putBoolean(LinkContract.CONNECTED, session?.ready == true)
        putString(LinkContract.PHONE_NAME, store.phoneName)
        putLong(LinkContract.LAST_SEEN, store.lastSeen)
        phoneBattery?.let { (level, charging) ->
            level?.let { putInt(LinkContract.BATTERY, it) }
            putBoolean(LinkContract.CHARGING, charging)
        }
        putBoolean(LinkContract.REMOVED_ON_PHONE, store.removedOnPhone)
        mismatch?.let { (kind, version) ->
            putInt(LinkContract.MISMATCH, kind)
            putString(LinkContract.MISMATCH_VERSION, version)
        }
        putInt(LinkContract.PAIRING, pairingUi)
        putInt(LinkContract.PAIRING_FAILURES, pairingFailures)
        synchronized(lock) { offer }?.let {
            putString(LinkContract.QR, it.qr.encode())
            putString(LinkContract.CODE, it.code)
        }
        putBoolean(LinkContract.FLAG_TIME, store.timeFromPhone)
        putBoolean(LinkContract.FLAG_ZONE, store.zoneFromPhone)
        putBoolean(LinkContract.FLAG_NOTIFICATIONS, store.notificationsFromPhone)
        putBoolean(LinkContract.FLAG_MEDIA, store.mediaFromPhone)
        putBoolean(LinkContract.FLAG_HEALTH, store.healthToPhone)
    }

    fun setFlag(key: String, value: Boolean) {
        when (key) {
            LinkContract.FLAG_TIME -> store.timeFromPhone = value
            LinkContract.FLAG_ZONE -> store.zoneFromPhone = value
            LinkContract.FLAG_NOTIFICATIONS -> {
                store.notificationsFromPhone = value
                notifications.onWantedChanged()
            }
            LinkContract.FLAG_MEDIA -> {
                store.mediaFromPhone = value
                media.onWantedChanged()
            }
            LinkContract.FLAG_HEALTH -> store.healthToPhone = value
            else -> return
        }
        session?.onFlagsChanged()
        changed()
    }

    /** Settings follows [STATE_URI]. */
    fun changed() {
        context.contentResolver.notifyChange(STATE_URI, null)
    }

    companion object {
        private const val TAG = "Bridge"
        private const val MAX_ATTEMPTS = 3
        private const val MAX_PRE_AUTH = 2
        private const val OFFER_LIFETIME_MS = 5 * 60_000L
        private const val KEEP_ALIVE_MS = 90_000L
        private const val FAST_ADVERTISING_MS = 60_000L
        private const val ADVERTISING_RETRY_MS = 1_000L
        private const val ADVERTISING_RETRY_MAX_MS = 30_000L
        val STATE_URI: Uri = "content://${LinkContract.AUTHORITY}/state".toUri()
    }
}
