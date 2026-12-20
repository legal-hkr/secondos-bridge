package sh.hnet.secondos.link

import android.Manifest
import android.annotation.SuppressLint
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothGatt
import android.bluetooth.BluetoothGattCallback
import android.bluetooth.BluetoothGattCharacteristic
import android.bluetooth.BluetoothProfile
import android.bluetooth.BluetoothSocket
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import androidx.annotation.RequiresPermission
import androidx.core.content.ContextCompat
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import sh.hnet.secondos.compat.Platform
import sh.hnet.secondos.protocol.pairing.BridgeUuids
import sh.hnet.secondos.protocol.pairing.StartInfo
import java.io.IOException
import java.util.concurrent.Executors
import kotlin.coroutines.resume

/** A Bluetooth step failed; [reason] tells the UI which failure page or state to show. */
class LinkFailure(val reason: Reason, message: String, cause: Throwable? = null) : Exception(message, cause) {
    enum class Reason { NOT_FOUND, BLUETOOTH_OFF, PAIRING_FAILED, NO_PERMISSION }
}

/**
 * The GATT connection to the watch (LOGIKA-2 §4): it stays up for the whole link (the L2CAP channel rides on the same
 * LE connection, and the phone sets the connection's priority through it). Its only data is the start
 * characteristic: the core version and the channel's PSM.
 */
class GattLink private constructor(private val device: BluetoothDevice) : BluetoothGattCallback() {
    // Written by whoever uses the link, read by the stack's callbacks and by whoever closes it
    @Volatile private var gatt: BluetoothGatt? = null
    private val connected = CompletableDeferred<Unit>()
    @Volatile private var discovered: CompletableDeferred<Boolean>? = null
    @Volatile private var read: CompletableDeferred<ByteArray?>? = null

    /** Completes when the connection drops, at any time after it was made. */
    val disconnected = CompletableDeferred<Unit>()

    override fun onConnectionStateChange(gatt: BluetoothGatt, status: Int, newState: Int) {
        if (newState == BluetoothProfile.STATE_CONNECTED && status == BluetoothGatt.GATT_SUCCESS) {
            connected.complete(Unit)
        } else if (newState == BluetoothProfile.STATE_DISCONNECTED) {
            connected.completeExceptionally(LinkFailure(LinkFailure.Reason.NOT_FOUND, "GATT connection failed ($status)"))
            // Before those who wait are told: whoever comes to wait from here on sees it first (readStart; review)
            disconnected.complete(Unit)
            discovered?.complete(false)
            read?.complete(null)
        }
    }

    override fun onServicesDiscovered(gatt: BluetoothGatt, status: Int) {
        discovered?.complete(status == BluetoothGatt.GATT_SUCCESS)
    }

    override fun onCharacteristicRead(gatt: BluetoothGatt, characteristic: BluetoothGattCharacteristic, value: ByteArray, status: Int) {
        read?.complete(if (status == BluetoothGatt.GATT_SUCCESS) value else null)
    }

    /** Discovers the services and reads the start characteristic. Reading it needs encryption, so it follows bonding. */
    @RequiresPermission(Manifest.permission.BLUETOOTH_CONNECT)
    suspend fun readStart(): StartInfo {
        val g = gatt ?: throw IOException("Not connected")
        // A step that takes too long fails as any other does: a timeout that cancels would pass for the caller's own
        // end, and ended the connection loop for good (review)
        val services = CompletableDeferred<Boolean>().also { discovered = it }
        // Gone before anyone waited here: the callback found nobody to tell
        if (disconnected.isCompleted) throw IOException("Not connected")
        if (!g.discoverServices()) throw IOException("Discovery not started")
        if (withTimeoutOrNull(TIMEOUT_MS) { services.await() } != true) throw IOException("Discovery failed")
        val characteristic = g.getService(BridgeUuids.SERVICE)?.getCharacteristic(BridgeUuids.START)
            ?: throw LinkFailure(LinkFailure.Reason.NOT_FOUND, "Not a SecondOS watch")
        val value = CompletableDeferred<ByteArray?>().also { read = it }
        if (disconnected.isCompleted) throw IOException("Not connected")
        if (!g.readCharacteristic(characteristic)) throw IOException("Read not started")
        val bytes = withTimeoutOrNull(TIMEOUT_MS) { value.await() } ?: throw IOException("Read failed")
        return StartInfo.decode(bytes) ?: throw IOException("Bad start characteristic")
    }

    /** Low power while idle, high while a pairing or a larger transfer runs (LOGIKA-2 §4). */
    @RequiresPermission(Manifest.permission.BLUETOOTH_CONNECT)
    fun setFast(fast: Boolean) {
        gatt?.requestConnectionPriority(if (fast) BluetoothGatt.CONNECTION_PRIORITY_HIGH else BluetoothGatt.CONNECTION_PRIORITY_LOW_POWER)
    }

    /**
     * The L2CAP channel to the bridge, without the stack's security requirement: Android's stack refuses its
     * "encrypted and authenticated" channel over a bond made without a code (D49 A; LOGIKA-2 §1's fallback, first
     * test 17 Dec 2026). The link is encrypted by the bond (the start characteristic needed it), and Noise
     * authenticates and encrypts end to end. Blocking; run off the main thread.
     */
    @RequiresPermission(Manifest.permission.BLUETOOTH_CONNECT)
    suspend fun openChannel(psm: Int, onCreated: (BluetoothSocket) -> Unit = {}): BluetoothSocket = withContext(Dispatchers.IO) {
        val socket = device.createInsecureL2capChannel(psm)
        // connect() blocks beyond any cancellation: closing the socket is the way to cut it short
        onCreated(socket)
        try {
            socket.connect()
        } catch (e: IOException) {
            socket.close()
            throw e
        }
        socket
    }

    /** Ends the connection, or the wait for it: whoever waits is told it won't come. */
    @RequiresPermission(Manifest.permission.BLUETOOTH_CONNECT)
    fun close() {
        gatt?.disconnect()
        gatt?.close()
        gatt = null
        connected.completeExceptionally(LinkFailure(LinkFailure.Reason.NOT_FOUND, "Closed"))
        disconnected.complete(Unit)
        discovered?.complete(false)
        read?.complete(null)
    }

    companion object {
        private const val TIMEOUT_MS = 15_000L
        private const val CONNECT_TIMEOUT_MS = 30_000L
        private val executor = Executors.newSingleThreadExecutor()

        /**
         * Connects to the watch: now, giving up after [CONNECT_TIMEOUT_MS]; or, in the [background], whenever the
         * watch comes into range – then this returns only once it has, or [close] was called on the link, which
         * [onCreated] hands out before the wait.
         */
        @RequiresPermission(Manifest.permission.BLUETOOTH_CONNECT)
        suspend fun connect(context: Context, device: BluetoothDevice, background: Boolean = false, onCreated: (GattLink) -> Unit = {}): GattLink {
            val link = GattLink(device)
            link.gatt = Platform.connectGatt(context, device, executor, link, background) ?: throw LinkFailure(LinkFailure.Reason.NOT_FOUND, "connectGatt failed")
            onCreated(link)
            try {
                if (background) link.connected.await() else withTimeout(CONNECT_TIMEOUT_MS) { link.connected.await() }
            } catch (e: TimeoutCancellationException) {
                link.close()
                throw LinkFailure(LinkFailure.Reason.NOT_FOUND, "Watch not found", e)
            } catch (e: CancellationException) {
                // The caller's own end: not a watch that wasn't found
                link.close()
                throw e
            } catch (e: Exception) {
                link.close()
                throw if (e is LinkFailure) e else LinkFailure(LinkFailure.Reason.NOT_FOUND, "Watch not found", e)
            }
            return link
        }
    }
}

/**
 * Bonds with the watch, or returns at once when it is bonded already. Right after the system's companion dialog the
 * system skips its own pairing dialog (D49), so nothing shows on either side.
 */
@RequiresPermission(Manifest.permission.BLUETOOTH_CONNECT)
suspend fun ensureBond(context: Context, device: BluetoothDevice) {
    if (device.bondState == BluetoothDevice.BOND_BONDED) return
    // Bounded: a missed broadcast must not leave "Connecting…" for good (review, 17 Dec 2026)
    val result = withTimeoutOrNull(BOND_TIMEOUT_MS) { bond(context, device) } ?: (device.bondState == BluetoothDevice.BOND_BONDED)
    if (!result) throw LinkFailure(LinkFailure.Reason.PAIRING_FAILED, "Bonding failed")
}

@RequiresPermission(Manifest.permission.BLUETOOTH_CONNECT)
private suspend fun bond(context: Context, device: BluetoothDevice): Boolean = suspendCancellableCoroutine { continuation ->
    val receiver = object : BroadcastReceiver() {
        @SuppressLint("MissingPermission") // The caller holds BLUETOOTH_CONNECT; the receiver only reads the intent
        override fun onReceive(c: Context, intent: Intent) {
            val changed = intent.getParcelableExtra(BluetoothDevice.EXTRA_DEVICE, BluetoothDevice::class.java) ?: return
            if (changed.address != device.address) return
            when (intent.getIntExtra(BluetoothDevice.EXTRA_BOND_STATE, BluetoothDevice.ERROR)) {
                BluetoothDevice.BOND_BONDED -> finish(true)
                BluetoothDevice.BOND_NONE -> finish(false)
            }
        }

        fun finish(bonded: Boolean) {
            context.unregisterQuietly(this)
            if (continuation.isActive) continuation.resume(bonded)
        }
    }
    // Exported: the Bluetooth app's process sends it, not the system server, and a receiver that isn't exported
    // may not get it (review). The action is protected: only the system can send it.
    ContextCompat.registerReceiver(context, receiver, IntentFilter(BluetoothDevice.ACTION_BOND_STATE_CHANGED), ContextCompat.RECEIVER_EXPORTED)
    continuation.invokeOnCancellation { context.unregisterQuietly(receiver) }
    when {
        // Bonded meanwhile (the broadcast came before the receiver)
        device.bondState == BluetoothDevice.BOND_BONDED -> receiver.finish(true)
        // Under way already: false from createBond, the broadcast follows
        device.bondState == BluetoothDevice.BOND_BONDING -> Unit
        !device.createBond() -> receiver.finish(device.bondState == BluetoothDevice.BOND_BONDED)
    }
}

private const val BOND_TIMEOUT_MS = 30_000L

/** Unregisters a receiver that may have been unregistered already. */
fun Context.unregisterQuietly(receiver: BroadcastReceiver) {
    try {
        unregisterReceiver(receiver)
    } catch (_: IllegalArgumentException) {
        // Not registered (any more)
    }
}
