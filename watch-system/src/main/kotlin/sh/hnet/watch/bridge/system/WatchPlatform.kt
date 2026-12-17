package sh.hnet.watch.bridge.system

import android.app.timedetector.NetworkTimeSuggestion
import android.app.timedetector.TimeDetector
import android.app.timezonedetector.TimeZoneDetector
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.content.Context
import android.os.SystemProperties
import android.os.TimestampedValue
import android.util.Log

/** The platform calls of the bridge that only a system app on the watch's own framework has (LOGIKA-2 §2). */
object WatchPlatform {
    private const val TAG = "WatchPlatform"

    /**
     * The phone's time as "time from the network" (`SET_TIME`): Android 11's time detector weighs it as NTP's,
     * honors the user's "Automatic" switch and lets the newer of the two win (LOGIKA-1 §6).
     */
    fun suggestPhoneTime(context: Context, elapsedRealtime: Long, utcMillis: Long) {
        // Null when the service can't be found (SELinux, 17 Dec 2026: the bridge's domain had no access): said, not silent
        val detector = context.getSystemService(TimeDetector::class.java)
        if (detector == null) {
            Log.w(TAG, "Time detector not available")
            return
        }
        detector.suggestNetworkTime(NetworkTimeSuggestion(TimestampedValue(elapsedRealtime, utcMillis)).apply { addDebugInfo("SecondOS bridge: the phone") })
    }

    /** The phone's zone as a zone set by hand (`SUGGEST_MANUAL_TIME_AND_ZONE`): taken while automatic zone is off. */
    fun suggestPhoneZone(context: Context, zoneId: String) {
        val detector = context.getSystemService(TimeZoneDetector::class.java)
        if (detector == null) {
            Log.w(TAG, "Time zone detector not available")
            return
        }
        detector.suggestManualTimeZone(TimeZoneDetector.createManualTimeZoneSuggestion(zoneId, "SecondOS bridge: the phone"))
    }

    /** The LE I/O capability is "none" (`BLUETOOTH_PRIVILEGED`); stored by the stack, in effect after Bluetooth restarts. */
    fun leIoCapabilityIsNone(adapter: BluetoothAdapter): Boolean = adapter.leIoCapability == BluetoothAdapter.IO_CAPABILITY_NONE

    fun setLeIoCapabilityNone(adapter: BluetoothAdapter): Boolean = adapter.setLeIoCapability(BluetoothAdapter.IO_CAPABILITY_NONE)

    /** Bluetooth off and on (`BLUETOOTH_ADMIN`), for the I/O capability to take effect. */
    fun disable(adapter: BluetoothAdapter): Boolean = adapter.disable()

    fun enable(adapter: BluetoothAdapter): Boolean = adapter.enable()

    /** The watch's Bluetooth name, its name everywhere (Settings' "Nazwa zegarka"); `BLUETOOTH` / `BLUETOOTH_ADMIN` on Android 11. */
    fun name(adapter: BluetoothAdapter): String? = adapter.name

    fun setName(adapter: BluetoothAdapter, name: String): Boolean = adapter.setName(name)

    /** Removes the bond with a device (a system API, `BLUETOOTH_ADMIN`). */
    fun removeBond(device: BluetoothDevice): Boolean = device.removeBond()

    /** A system property, e.g. `ro.secondos.version`. */
    fun property(name: String): String = SystemProperties.get(name)
}
