package sh.hnet.secondos.link

import android.annotation.SuppressLint
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothSocket
import android.bluetooth.le.ScanFilter
import android.companion.AssociationInfo
import android.companion.AssociationRequest
import android.companion.BluetoothLeDeviceFilter
import android.companion.CompanionDeviceManager
import android.content.Context
import android.content.IntentSender
import android.location.LocationManager
import android.os.ParcelUuid
import android.util.Log
import java.security.SecureRandom
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import sh.hnet.secondos.compat.Platform
import sh.hnet.secondos.protocol.handshake.HandshakeRefused
import sh.hnet.secondos.protocol.handshake.PhoneHandshake
import sh.hnet.secondos.protocol.link.SecureChannel
import sh.hnet.secondos.protocol.link.StreamFrameChannel
import sh.hnet.secondos.protocol.pairing.AdvertData
import sh.hnet.secondos.protocol.pairing.BridgeUuids
import sh.hnet.secondos.protocol.pairing.QrPayload
import sh.hnet.secondos.protocol.wire.Agreement
import sh.hnet.secondos.protocol.wire.Codec
import sh.hnet.secondos.protocol.wire.Goodbye
import sh.hnet.secondos.protocol.wire.GoodbyeReason
import sh.hnet.secondos.protocol.wire.Hello
import sh.hnet.secondos.protocol.wire.Negotiation
import sh.hnet.secondos.protocol.wire.RefusalReason

/** What the user scanned or typed. */
sealed interface PairingCode {
    class Qr(val payload: QrPayload) : PairingCode

    class Typed(val digits: String) : PairingCode
}

/** The failure pages of adding a watch (SPEC §4.6). */
enum class PairingFailure {
    NOT_FOUND, BLUETOOTH_OFF, DECLINED, CODE_EXPIRED, PAIRING_FAILED, HAS_PHONE, UPDATE_APP, UPDATE_WATCH,

    /** The link failed before the code was used (GATT, bonding, the channel): the code on the watch is still valid. */
    CONNECT_FAILED,

    /**
     * Location is off: the system's companion dialog then finds no device (owner's test, 17 Dec 2026). Only the
     * setting is read (no permission, no position); reconnecting to a paired watch works with it off.
     */
    LOCATION_OFF,
}

/** Whether the phone's location setting is on (LocationManager, no permission needed). */
fun locationEnabled(context: Context): Boolean = context.getSystemService(LocationManager::class.java)?.isLocationEnabled != false

sealed interface PairingState {
    data object Idle : PairingState

    /** The system's companion dialog is ready: the UI launches it. */
    class Consent(val intentSender: IntentSender) : PairingState

    /** Pairing, the key exchange and the first sync (SPEC §4.5); [name] once known. */
    data class Connecting(val name: String?) : PairingState

    /** A wrong typed code (SPEC §4.3): the association stays, the user types again. */
    data class WrongCode(val attemptsLeft: Int) : PairingState

    /** The watch shows a new code now. */
    data object TooManyAttempts : PairingState

    /** [watchVersion]: the watch's SecondOS, for the version failures. */
    data class Failed(val failure: PairingFailure, val typed: Boolean, val watchVersion: String? = null) : PairingState

    data object Done : PairingState
}

/**
 * Adding a watch (LOGIKA-2 §3, SPEC §4.4–§4.6): the system's companion dialog for exactly the watch on the scanned
 * code (the code's tag in the watch's advertising) or for a watch in pairing mode (a typed code); bonding, which the
 * system confirms without a second dialog right after the first; the start characteristic, the L2CAP channel, the
 * handshake and Hello. Every failure undoes what was made, except a wrong typed code, which keeps the association so
 * the user types again without a second dialog.
 */
class Pairing(private val context: Context, private val store: WatchStore, private val keys: KeyVault, private val link: WatchLink) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default + CoroutineExceptionHandler { _, e -> Log.e(TAG, "Unhandled", e) })
    private val random = SecureRandom()
    private val cdm: CompanionDeviceManager = context.getSystemService(CompanionDeviceManager::class.java)
    private val adapter: BluetoothAdapter? = context.getSystemService(BluetoothManager::class.java)?.adapter

    private val _state = MutableStateFlow<PairingState>(PairingState.Idle)
    val state: StateFlow<PairingState> = _state.asStateFlow()

    // Read and written on the main thread (the UI, the CDM callbacks through the main executor) and by the connecting
    // coroutine: volatile, and every CDM callback checks it belongs to the current attempt (review, 17 Dec 2026)
    @Volatile private var code: PairingCode? = null
    @Volatile private var association: AssociationInfo? = null
    @Volatile private var job: Job? = null
    @Volatile private var attempt = 0

    /** The channel and the GATT link of the attempt under way, closed by [cancel] (a blocking read can't be cancelled). */
    @Volatile private var openSocket: BluetoothSocket? = null
    @Volatile private var openGatt: GattLink? = null

    fun start(newCode: PairingCode) {
        job?.cancel()
        closeLink()
        code = newCode
        link.pairing = true
        val token = ++attempt
        val kept = association
        if (kept != null && newCode is PairingCode.Typed) {
            // A typed code again after a wrong one: the same watch, no second dialog (review: "Connecting" again, or
            // the connecting page would see the old wrong-code state and go back)
            _state.value = PairingState.Connecting(null)
            job = scope.launch { connect(kept) }
            return
        }
        cleanUp()
        if (adapter?.isEnabled != true) {
            fail(PairingFailure.BLUETOOTH_OFF)
            return
        }
        if (!locationEnabled(context)) {
            fail(PairingFailure.LOCATION_OFF)
            return
        }
        val (data, mask) = when (newCode) {
            is PairingCode.Qr -> AdvertData.filterForTag(newCode.payload.tag)
            is PairingCode.Typed -> AdvertData.filterForPairing()
        }
        val filter = BluetoothLeDeviceFilter.Builder()
            .setScanFilter(ScanFilter.Builder().setServiceData(ParcelUuid(BridgeUuids.SERVICE), data, mask).build())
            .build()
        val request = AssociationRequest.Builder()
            .addDeviceFilter(filter)
            .setSingleDevice(true)
            .setDeviceProfile(AssociationRequest.DEVICE_PROFILE_WATCH)
            .build()
        _state.value = PairingState.Connecting(null)
        cdm.associate(request, context.mainExecutor, object : CompanionDeviceManager.Callback() {
            override fun onAssociationPending(intentSender: IntentSender) {
                if (token == attempt) _state.value = PairingState.Consent(intentSender)
            }

            override fun onAssociationCreated(associationInfo: AssociationInfo) {
                if (token != attempt) {
                    // A late answer to an attempt given up: its association goes
                    link.removeAssociation(associationInfo.id, associationInfo.deviceMacAddress?.toString() ?: "")
                    return
                }
                association = associationInfo
                _state.value = PairingState.Connecting(null)
                job = scope.launch { connect(associationInfo) }
            }

            override fun onFailure(error: CharSequence?) {
                Log.i(TAG, "Association not made")
                if (token == attempt && association == null) fail(PairingFailure.DECLINED)
            }
        })
    }

    /** "Try again" on a failure page: the same code from the start. */
    fun retry() {
        code?.let { start(it) }
    }

    /** The system's dialog closed without a result (the user backed out of it). */
    fun consentDismissed() {
        if (association == null && _state.value is PairingState.Consent) fail(PairingFailure.DECLINED)
    }

    /** Close or Back while connecting, or leaving a failure page: nothing half-made stays (SPEC §4.5). */
    fun cancel() {
        attempt++
        job?.cancel()
        job = null
        closeLink()
        cleanUp()
        code = null
        _state.value = PairingState.Idle
        link.pairing = false
        link.wake()
    }

    @SuppressLint("MissingPermission") // The watch profile's dialog grants the nearby-devices permission before any of this runs
    private suspend fun connect(info: AssociationInfo) {
        val adapter = adapter ?: return fail(PairingFailure.BLUETOOTH_OFF)
        val device = info.associatedDevice?.bleDevice?.device
            ?: info.deviceMacAddress?.let { adapter.getRemoteLeDevice(it.toString().uppercase(), BluetoothDevice.ADDRESS_TYPE_RANDOM) }
            ?: return fail(PairingFailure.NOT_FOUND)
        val bondedBefore = adapter.bondedDevices.map { it.address }.toSet()
        var gatt: GattLink? = null
        var socket: BluetoothSocket? = null
        var handedOver = false
        var handshakeStarted = false
        var watchdog: Job? = null
        try {
            gatt = GattLink.connect(context, device)
            openGatt = gatt
            gatt.setFast(true)
            _state.value = PairingState.Connecting(device.name)
            ensureBond(context, device)
            val start = gatt.readStart()
            socket = gatt.openChannel(start.psm)
            openSocket = socket
            val open = socket
            // The handshake reads block and can't be cancelled: a watchdog closes the channel (review)
            watchdog = scope.launch {
                delay(HANDSHAKE_TIMEOUT_MS)
                Log.i(TAG, "Handshake timed out")
                open.close()
            }
            val channel = StreamFrameChannel(open.inputStream, open.outputStream) { open.close() }
            val phoneKey = keys.phoneKey()
            handshakeStarted = true
            val secure = withContext(Dispatchers.IO) {
                withTimeout(HANDSHAKE_TIMEOUT_MS) {
                    when (val current = code) {
                        is PairingCode.Qr -> PhoneHandshake.pairWithQr(channel, phoneKey, current.payload, random)
                        is PairingCode.Typed -> PhoneHandshake.pairWithCode(channel, phoneKey, current.digits, random)
                        null -> throw CancellationException("No code")
                    }
                }
            }
            val local = link.localHello()
            val remote = exchangeHello(secure, local)
            when (val agreement = Negotiation.agree(local, remote)) {
                is Agreement.Mismatch -> {
                    withContext(Dispatchers.IO) { secure.send(Codec.frame(Goodbye(GoodbyeReason.VERSION.code))) }
                    secure.close()
                    return fail(if (agreement.peerIsNewer) PairingFailure.UPDATE_APP else PairingFailure.UPDATE_WATCH, remote.device?.systemVersion)
                }
                is Agreement.Agreed -> Unit
            }
            watchdog.cancel()
            val bonded = adapter.bondedDevices.map { it.address }.filter { it !in bondedBefore }
            val address = info.deviceMacAddress?.toString() ?: device.address
            // Presence first: if it fails, nothing was stored (review)
            Platform.startObservingPresence(cdm, info.id, address)
            store.save(
                WatchRecord(
                    associationId = info.id,
                    address = address,
                    deviceAddress = bonded.singleOrNull() ?: device.address,
                    watchKey = secure.remoteStatic,
                    name = remote.device?.name ?: device.name,
                    model = remote.device?.model,
                    manufacturer = remote.device?.manufacturer,
                    systemVersion = remote.device?.systemVersion,
                    lastSeen = System.currentTimeMillis(),
                    forgottenByWatch = false,
                ),
            )
            association = null
            code = null
            openSocket = null
            openGatt = null
            _state.value = PairingState.Done
            handedOver = true
            val linkGatt = gatt
            // The session goes on in the link; the pairing is over
            scope.launch { link.adoptPairedSession(secure, linkGatt, remote) }
        } catch (e: TimeoutCancellationException) {
            // A step that took too long is a failure, not this pairing's own end: passed on as a cancellation it left
            // the page on "Connecting" and the link asleep for good (review). The pairing's own end still goes first
            currentCoroutineContext().ensureActive()
            Log.i(TAG, "Pairing failed (${if (handshakeStarted) "handshake" else "link"}): timed out")
            fail(if (handshakeStarted) PairingFailure.PAIRING_FAILED else PairingFailure.CONNECT_FAILED)
        } catch (e: CancellationException) {
            throw e
        } catch (e: HandshakeRefused) {
            Log.i(TAG, "Refused: ${e.reason}")
            when (e.reason) {
                RefusalReason.WRONG_CODE -> _state.value = PairingState.WrongCode(e.attemptsLeft ?: 0)
                RefusalReason.TOO_MANY_ATTEMPTS -> _state.value = PairingState.TooManyAttempts
                RefusalReason.CODE_EXPIRED -> fail(PairingFailure.CODE_EXPIRED)
                RefusalReason.HAS_PHONE -> fail(PairingFailure.HAS_PHONE)
                RefusalReason.CORE_VERSION -> fail(PairingFailure.UPDATE_APP)
                else -> fail(PairingFailure.PAIRING_FAILED)
            }
        } catch (e: LinkFailure) {
            Log.i(TAG, "Link failure: ${e.reason}: ${e.message}")
            // Bonding failed, before the code was used: the watch still shows the same one
            fail(if (e.reason == LinkFailure.Reason.NOT_FOUND) PairingFailure.NOT_FOUND else PairingFailure.CONNECT_FAILED)
        } catch (e: Exception) {
            // IOException, CryptoFailure, a timeout: the channel or the keys failed
            // No secrets in these messages: the stack's and the protocol's own words, to tell the steps apart
            Log.i(TAG, "Pairing failed (${if (handshakeStarted) "handshake" else "link"}): ${e.javaClass.simpleName}: ${e.message}")
            fail(if (handshakeStarted) PairingFailure.PAIRING_FAILED else PairingFailure.CONNECT_FAILED)
        } finally {
            // Also on a failure (review: it closed the closed socket 30 s later and logged a timeout)
            watchdog?.cancel()
            if (!handedOver) {
                socket?.close()
                gatt?.close()
            }
        }
    }

    /** Hello both ways right after the handshake; with a QR code the watch waits for it as proof of the secret. */
    private suspend fun exchangeHello(secure: SecureChannel, local: Hello): Hello = withContext(Dispatchers.IO) {
        withTimeout(HANDSHAKE_TIMEOUT_MS) {
            secure.send(Codec.frame(local, 1))
            var hello: Hello? = null
            while (hello == null) hello = secure.receive().firstNotNullOfOrNull { Codec.decode(it) as? Hello }
            hello
        }
    }

    private fun fail(failure: PairingFailure, watchVersion: String? = null) {
        val typed = code is PairingCode.Typed
        cleanUp()
        _state.value = PairingState.Failed(failure, typed, watchVersion)
        link.pairing = false
    }

    /** Removes an association made by this pairing and not finished. */
    private fun cleanUp() {
        val made = association ?: return
        association = null
        link.removeAssociation(made.id, made.deviceMacAddress?.toString() ?: "")
    }

    private fun closeLink() {
        try {
            openSocket?.close()
        } catch (_: java.io.IOException) {
            // Closed already
        }
        openSocket = null
        openGatt?.let { closeGatt(it) }
        openGatt = null
    }

    @SuppressLint("MissingPermission") // Only a link the pairing opened, with the permission it had then
    private fun closeGatt(gatt: GattLink) = gatt.close()

    private companion object {
        const val TAG = "Pairing"
        const val HANDSHAKE_TIMEOUT_MS = 30_000L
    }
}
