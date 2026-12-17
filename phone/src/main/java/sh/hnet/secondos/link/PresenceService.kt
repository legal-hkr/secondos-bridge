package sh.hnet.secondos.link

import android.companion.AssociationInfo
import android.companion.CompanionDeviceService
import android.companion.DevicePresenceEvent
import android.os.Build
import androidx.annotation.RequiresApi
import sh.hnet.secondos.SecondOSApplication

/**
 * The system binds this service while the watch is near and wakes the app for it (LOGIKA-1 §2, D54 A): no permanent
 * notification. Android 16 and later report events; before, appeared and disappeared.
 */
class PresenceService : CompanionDeviceService() {
    private val link get() = (application as SecondOSApplication).link

    private companion object {
        // Kept across bindings: the system binds the service anew for each stretch of presence
        @Volatile var seen = false
        @Volatile var connected = false
    }

    @RequiresApi(Build.VERSION_CODES.BAKLAVA)
    override fun onDevicePresenceEvent(event: DevicePresenceEvent) {
        // Seen by scanning and connected are separate: the watch stops advertising while connected, so "disappeared"
        // by scanning says nothing while the link is up (review, 17 Dec 2026)
        when (event.event) {
            DevicePresenceEvent.EVENT_BLE_APPEARED -> seen = true
            DevicePresenceEvent.EVENT_BLE_DISAPPEARED -> seen = false
            DevicePresenceEvent.EVENT_BT_CONNECTED -> connected = true
            DevicePresenceEvent.EVENT_BT_DISCONNECTED -> connected = false
            DevicePresenceEvent.EVENT_ASSOCIATION_REMOVED -> {
                link.onAssociationRemoved(event.associationId)
                return
            }
            else -> return
        }
        link.onPresence(seen || connected)
    }

    @Deprecated("Android 14 and 15 only; Android 16 calls onDevicePresenceEvent")
    @Suppress("OVERRIDE_DEPRECATION")
    override fun onDeviceAppeared(associationInfo: AssociationInfo) = link.onPresence(true)

    @Deprecated("Android 14 and 15 only; Android 16 calls onDevicePresenceEvent")
    @Suppress("OVERRIDE_DEPRECATION")
    override fun onDeviceDisappeared(associationInfo: AssociationInfo) = link.onPresence(false)
}
