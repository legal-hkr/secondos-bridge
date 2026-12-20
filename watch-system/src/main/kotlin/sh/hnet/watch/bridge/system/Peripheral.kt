package sh.hnet.watch.bridge.system

import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothGatt
import android.bluetooth.BluetoothGattCharacteristic
import android.bluetooth.BluetoothGattServer
import android.bluetooth.BluetoothGattServerCallback
import android.bluetooth.BluetoothGattService
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothServerSocket
import android.bluetooth.BluetoothSocket
import android.bluetooth.le.AdvertiseData
import android.bluetooth.le.AdvertisingSet
import android.bluetooth.le.AdvertisingSetCallback
import android.bluetooth.le.AdvertisingSetParameters
import android.content.Context
import android.os.ParcelUuid
import android.util.Log
import java.io.IOException
import java.util.UUID

/**
 * The watch as a Bluetooth LE peripheral for the phone (LOGIKA-2 §4): one GATT service with the start
 * characteristic (readable over an encrypted link only), one L2CAP channel listened on with the stack's encryption,
 * and legacy connectable advertising with our service data. Calls of Android 11's own API, made here as Settings
 * makes its platform calls.
 */
class Peripheral(
    private val context: Context,
    private val service: UUID,
    private val start: UUID,
    private val listener: Listener,
) {
    interface Listener {
        /** The start characteristic's value for the channel's [psm]. */
        fun startValue(psm: Int): ByteArray

        /** A phone opened the channel; the callee owns the socket. Called on the accepting thread. */
        fun onChannel(socket: BluetoothSocket)

        /** The connection to the device at [address] is gone, as the Bluetooth stack says it: so is any channel on it. */
        fun onDisconnected(address: String)

        /** Advertising asked for by [advertise] started, or didn't: a watch that doesn't advertise can't be found. */
        fun onAdvertising(started: Boolean)
    }

    private val manager = context.getSystemService(BluetoothManager::class.java)
    private val adapter: BluetoothAdapter? get() = manager?.adapter
    private var gatt: BluetoothGattServer? = null
    private var server: BluetoothServerSocket? = null
    private var acceptor: Thread? = null
    private var advertising: AdvertisingSet? = null
    private var advertisingCallback: AdvertisingSetCallback? = null

    /** Devices connected to the GATT server over LE now (the pairing's bond is accepted only for one of them). */
    private val connected = java.util.Collections.synchronizedSet(mutableSetOf<String>())

    fun isConnected(address: String): Boolean = address in connected

    /** The channel's PSM while listening, else 0. */
    @Volatile var psm: Int = 0
        private set

    /** Opens the GATT service and the channel; false if Bluetooth isn't ready. Services first, then advertising. */
    @Synchronized
    fun open(): Boolean {
        if (gatt != null) return true
        val adapter = adapter ?: return false
        if (!adapter.isEnabled) return false
        val listening = try {
            // Without the stack's own security requirement (LOGIKA-2 §1, the fallback it planned): the phone's stack
            // refuses an "encrypted and authenticated" channel over a bond made without a code (D49 A; first test,
            // 17 Dec 2026). The LE link is encrypted by the bond anyway (the start characteristic needs it), Noise
            // authenticates and encrypts end to end, and the bridge takes channels from bonded devices only.
            adapter.listenUsingInsecureL2capChannel()
        } catch (e: IOException) {
            Log.w(TAG, "No L2CAP channel", e)
            return false
        }
        server = listening
        psm = listening.psm
        val callback = object : BluetoothGattServerCallback() {
            override fun onConnectionStateChange(device: BluetoothDevice, status: Int, newState: Int) {
                if (newState == android.bluetooth.BluetoothProfile.STATE_CONNECTED) {
                    connected += device.address
                } else {
                    connected -= device.address
                    if (newState == android.bluetooth.BluetoothProfile.STATE_DISCONNECTED) listener.onDisconnected(device.address)
                }
            }

            override fun onCharacteristicReadRequest(device: BluetoothDevice, requestId: Int, offset: Int, characteristic: BluetoothGattCharacteristic) {
                val value = listener.startValue(psm)
                val server = gatt ?: return
                if (characteristic.uuid != start || offset > value.size) {
                    server.sendResponse(device, requestId, BluetoothGatt.GATT_INVALID_OFFSET, offset, null)
                } else {
                    server.sendResponse(device, requestId, BluetoothGatt.GATT_SUCCESS, offset, value.copyOfRange(offset, value.size))
                }
            }
        }
        val opened = manager.openGattServer(context, callback) ?: run {
            close()
            return false
        }
        gatt = opened
        val characteristic = BluetoothGattCharacteristic(
            start,
            BluetoothGattCharacteristic.PROPERTY_READ,
            // Encrypted, not MITM: the phone bonds "without a code" (D49 A); the keys of our own protect the rest
            BluetoothGattCharacteristic.PERMISSION_READ_ENCRYPTED,
        )
        opened.addService(BluetoothGattService(service, BluetoothGattService.SERVICE_TYPE_PRIMARY).apply { addCharacteristic(characteristic) })
        acceptor = Thread({ acceptLoop(listening) }, "bridge-accept").apply { start() }
        return true
    }

    private fun acceptLoop(listening: BluetoothServerSocket) {
        while (true) {
            val socket = try {
                listening.accept()
            } catch (_: IOException) {
                // Closed: Bluetooth went off or the bridge stopped
                return
            }
            if (socket.remoteDevice.bondState != BluetoothDevice.BOND_BONDED) {
                Log.w(TAG, "Channel from a device that isn't bonded: closed")
                try {
                    socket.close()
                } catch (_: IOException) {
                    // Closed already
                }
                continue
            }
            listener.onChannel(socket)
        }
    }

    /**
     * Advertises [data] as our service data, for as long as it is left on: [fast] about every 100 ms, else about
     * every second. The listener hears whether it started.
     */
    @Synchronized
    fun advertise(data: ByteArray, fast: Boolean) {
        stopAdvertising()
        val advertiser = adapter?.bluetoothLeAdvertiser ?: return
        val parameters = AdvertisingSetParameters.Builder()
            .setLegacyMode(true)
            .setConnectable(true)
            .setScannable(true)
            .setInterval(if (fast) AdvertisingSetParameters.INTERVAL_LOW else AdvertisingSetParameters.INTERVAL_HIGH)
            .setTxPowerLevel(AdvertisingSetParameters.TX_POWER_MEDIUM)
            .build()
        val content = AdvertiseData.Builder().setIncludeDeviceName(false).addServiceData(ParcelUuid(service), data).build()
        val callback = object : AdvertisingSetCallback() {
            override fun onAdvertisingSetStarted(set: AdvertisingSet?, txPower: Int, status: Int) {
                if (status != ADVERTISE_SUCCESS) Log.w(TAG, "Advertising failed: $status") else Log.i(TAG, "Advertising started (${if (fast) "fast" else "slow"})")
                // Still the one asked for last: an older one's word is of no interest
                val current = synchronized(this@Peripheral) { (advertisingCallback === this).also { if (it) advertising = set } }
                if (current) listener.onAdvertising(status == ADVERTISE_SUCCESS)
            }
        }
        advertisingCallback = callback
        try {
            advertiser.startAdvertisingSet(parameters, content, null, null, null, callback)
        } catch (e: IllegalStateException) {
            // Bluetooth went off between getting the advertiser and starting: it comes back with STATE_ON (review)
            Log.w(TAG, "Advertising not started: ${e.message}")
            advertisingCallback = null
        }
    }

    @Synchronized
    fun stopAdvertising() {
        try {
            advertisingCallback?.let { adapter?.bluetoothLeAdvertiser?.stopAdvertisingSet(it) }
        } catch (e: IllegalStateException) {
            Log.w(TAG, "Advertising not stopped: ${e.message}")
        }
        advertisingCallback = null
        advertising = null
    }

    @Synchronized
    fun close() {
        stopAdvertising()
        gatt?.close()
        gatt = null
        connected.clear()
        try {
            server?.close()
        } catch (_: IOException) {
            // Closed already
        }
        server = null
        acceptor = null
        psm = 0
    }

    private companion object {
        const val TAG = "BridgePeripheral"
    }
}
