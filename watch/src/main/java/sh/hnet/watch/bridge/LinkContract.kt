package sh.hnet.watch.bridge

/**
 * The bridge's interface for Settings and the launcher (LOGIKA-2 §15): `ContentResolver.call` on [AUTHORITY], behind the signature
 * permission `sh.hnet.watch.permission.BRIDGE`; changes are announced on `content://<authority>/state`. Settings keeps
 * a copy of these names (`sh.hnet.watch.settings.phone.LinkContract`) and the launcher one of those it uses (`sh.hnet.watch.launcher.device.BridgeContract`): a change here is a change there.
 */
object LinkContract {
    const val AUTHORITY = "sh.hnet.watch.bridge.link"

    // Methods
    const val STATE = "state"
    const val START_PAIRING = "start_pairing"
    const val KEEP_PAIRING = "keep_pairing"
    const val STOP_PAIRING = "stop_pairing"
    /** arg: the device's address. True only for the device the pairing screen's code is being paired with (D49). */
    const val IS_PAIRING = "is_pairing"
    const val FORGET = "forget"
    const val SET_FLAG = "set_flag"

    /** For the launcher: the phone's quick replies in order, a string array under [VALUE]. */
    const val QUICK_REPLIES = "quick_replies"

    // The state's keys
    const val PAIRED = "paired"
    const val CONNECTED = "connected"
    const val PHONE_NAME = "phone_name"
    const val LAST_SEEN = "last_seen"
    const val BATTERY = "battery"
    const val CHARGING = "charging"
    const val REMOVED_ON_PHONE = "removed_on_phone"

    /** 0 none, [MISMATCH_UPDATE_PHONE] the phone app is too old, [MISMATCH_UPDATE_WATCH] the watch is. */
    const val MISMATCH = "mismatch"
    const val MISMATCH_UPDATE_PHONE = 1
    const val MISMATCH_UPDATE_WATCH = 2

    /** The SecondOS release the phone app names for [MISMATCH]: its newest for 1, its oldest for 2. */
    const val MISMATCH_VERSION = "mismatch_version"

    /** [PAIRING_NONE], [PAIRING_SHOWING] (with [QR] and [CODE]), [PAIRING_CONNECTING], [PAIRING_CONNECTED], [PAIRING_FAILED]. */
    const val PAIRING = "pairing"
    const val PAIRING_NONE = 0
    const val PAIRING_SHOWING = 1
    const val PAIRING_CONNECTING = 2
    const val PAIRING_CONNECTED = 3
    const val PAIRING_FAILED = 4
    const val QR = "qr"
    const val CODE = "code"

    /** Counts failed pairings: the pairing screen shows "Nie połączono" when it grows (a new code follows at once). */
    const val PAIRING_FAILURES = "pairing_failures"

    // Flags (the watch's own switches of S23 and S15), get in STATE, set with SET_FLAG(arg = key, "value")
    const val FLAG_TIME = "from_phone_time"
    const val FLAG_ZONE = "zone_from_phone"
    const val FLAG_NOTIFICATIONS = "from_phone_notifications"
    const val FLAG_MEDIA = "from_phone_media"

    /** What the watch measured goes to the phone (the key's name follows its neighbours'; the phone knows it by it). */
    const val FLAG_HEALTH = "from_phone_health"
    const val VALUE = "value"

    // What the sender of a phone notification's action intent gets as the broadcast's result code (`PendingIntent.send`
    // with an `OnFinished`), once the phone has answered
    const val ACTION_DONE = 1

    /** The action opens a screen: the phone shows a notification that opens it. */
    const val ACTION_OPEN_ON_PHONE = 2
    const val ACTION_FAILED = 3
}
