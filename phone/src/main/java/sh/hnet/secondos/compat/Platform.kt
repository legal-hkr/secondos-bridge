package sh.hnet.secondos.compat

import android.Manifest
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothGatt
import android.bluetooth.BluetoothGattCallback
import android.bluetooth.BluetoothGattConnectionSettings
import android.companion.CompanionDeviceManager
import android.companion.ObservingDevicePresenceRequest
import android.content.Context
import android.os.Build
import androidx.annotation.RequiresPermission
import java.util.concurrent.Executor

/**
 * The one place where the app picks an API by the system's version (owner's decision D52a, LOGIKA-2 §9): the newer
 * API where the system has it, otherwise the older one, which on that system has no successor yet. The older calls
 * are deprecated only on the newer systems they never run on.
 */
object Platform {
    /** The system wakes the app's companion service when the watch comes near or goes away. */
    fun startObservingPresence(cdm: CompanionDeviceManager, associationId: Int, address: String) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.BAKLAVA) {
            cdm.startObservingDevicePresence(ObservingDevicePresenceRequest.Builder().setAssociationId(associationId).build())
        } else {
            startObservingByAddress(cdm, address)
        }
    }

    fun stopObservingPresence(cdm: CompanionDeviceManager, associationId: Int, address: String) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.BAKLAVA) {
            cdm.stopObservingDevicePresence(ObservingDevicePresenceRequest.Builder().setAssociationId(associationId).build())
        } else {
            stopObservingByAddress(cdm, address)
        }
    }

    /** A GATT connection over LE, direct (not auto-connect): the app connects when the system says the watch is near. */
    @RequiresPermission(Manifest.permission.BLUETOOTH_CONNECT)
    fun connectGatt(context: Context, device: BluetoothDevice, executor: Executor, callback: BluetoothGattCallback): BluetoothGatt? =
        // The settings API was behind a flag in 17.0 and is final from 17.2 (QPR2)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.BAKLAVA && Build.VERSION.SDK_INT_FULL >= Build.VERSION_CODES_FULL.CINNAMON_BUN_2) {
            device.connectGatt(
                BluetoothGattConnectionSettings.Builder().setAutoConnectEnabled(false).setTransport(BluetoothDevice.TRANSPORT_LE).build(),
                executor,
                callback,
            )
        } else {
            connectGattLegacy(context, device, callback)
        }

    /** Removes the Bluetooth pairing with the watch; before Android 16 an app has no API for it (LOGIKA-2 §6). */
    @RequiresPermission(Manifest.permission.BLUETOOTH_CONNECT)
    fun removeBond(cdm: CompanionDeviceManager, associationId: Int): Boolean =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.BAKLAVA) cdm.removeBond(associationId) else false

    @Suppress("DEPRECATION")
    private fun startObservingByAddress(cdm: CompanionDeviceManager, address: String) = cdm.startObservingDevicePresence(address)

    @Suppress("DEPRECATION")
    private fun stopObservingByAddress(cdm: CompanionDeviceManager, address: String) = cdm.stopObservingDevicePresence(address)

    @RequiresPermission(Manifest.permission.BLUETOOTH_CONNECT)
    @Suppress("DEPRECATION")
    private fun connectGattLegacy(context: Context, device: BluetoothDevice, callback: BluetoothGattCallback): BluetoothGatt? =
        device.connectGatt(context, false, callback, BluetoothDevice.TRANSPORT_LE)
}
