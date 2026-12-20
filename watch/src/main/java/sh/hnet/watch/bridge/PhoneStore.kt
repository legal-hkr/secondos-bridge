package sh.hnet.watch.bridge

import android.content.Context
import android.util.Base64
import androidx.core.content.edit

/** The paired phone as the watch remembers it, and the watch's switches of what it takes from the phone. */
class PhoneStore(context: Context) {
    private val prefs = context.getSharedPreferences("phone", Context.MODE_PRIVATE)

    /** The phone's static key; null with no phone. */
    var phoneKey: ByteArray?
        get() = prefs.getString(KEY, null)?.let { Base64.decode(it, Base64.NO_WRAP) }
        set(value) = prefs.edit { if (value == null) remove(KEY) else putString(KEY, Base64.encodeToString(value, Base64.NO_WRAP)) }

    /** The phone's Bluetooth address as it connected when paired: the bond to remove when forgetting. */
    var phoneAddress: String?
        get() = prefs.getString(ADDRESS, null)
        set(value) = prefs.edit { putString(ADDRESS, value) }

    var phoneName: String?
        get() = prefs.getString(NAME, null)
        set(value) = prefs.edit { putString(NAME, value) }

    var lastSeen: Long
        get() = prefs.getLong(LAST_SEEN, 0)
        set(value) = prefs.edit { putLong(LAST_SEEN, value) }

    /** The phone forgot this watch ("Niesparowany – Usunięto na telefonie", watch SPEC §3.3). */
    var removedOnPhone: Boolean
        get() = prefs.getBoolean(REMOVED, false)
        set(value) = prefs.edit { putBoolean(REMOVED, value) }

    /** "Czas i strefa czasowa" (S23): the watch takes the phone's time. On by default. */
    var timeFromPhone: Boolean
        get() = prefs.getBoolean(LinkContract.FLAG_TIME, true)
        set(value) = prefs.edit { putBoolean(LinkContract.FLAG_TIME, value) }

    /** "Strefa czasowa z telefonu" (S15, D45): the watch takes the phone's zone too. On by default. */
    var zoneFromPhone: Boolean
        get() = prefs.getBoolean(LinkContract.FLAG_ZONE, true)
        set(value) = prefs.edit { putBoolean(LinkContract.FLAG_ZONE, value) }

    /** "Powiadomienia z telefonu" (S23): the watch shows the phone's notifications. On by default. */
    var notificationsFromPhone: Boolean
        get() = prefs.getBoolean(LinkContract.FLAG_NOTIFICATIONS, true)
        set(value) = prefs.edit { putBoolean(LinkContract.FLAG_NOTIFICATIONS, value) }

    /** "Sterowanie muzyką" (S23): the watch shows and controls what the phone plays. On by default. */
    var mediaFromPhone: Boolean
        get() = prefs.getBoolean(LinkContract.FLAG_MEDIA, true)
        set(value) = prefs.edit { putBoolean(LinkContract.FLAG_MEDIA, value) }

    /** "Dane o zdrowiu" (Settings S23): what the watch measured goes to the phone, when the phone asks for it. */
    var healthToPhone: Boolean
        get() = prefs.getBoolean(LinkContract.FLAG_HEALTH, true)
        set(value) = prefs.edit { putBoolean(LinkContract.FLAG_HEALTH, value) }

    /**
     * Phone notifications dismissed on the watch without the link, by key: when, and the phone's post time the watch
     * saw. Sent when the link is back (LOGIKA-3 §5).
     */
    var pendingDismissals: Map<String, Pair<Long, Long>>
        get() = prefs.getStringSet(DISMISSALS, null).orEmpty().mapNotNull { entry ->
            // "when|postTime|key": the key may hold any character, the two numbers none of '|'
            val parts = entry.split('|', limit = 3)
            if (parts.size != 3) return@mapNotNull null
            parts[2] to ((parts[0].toLongOrNull() ?: return@mapNotNull null) to (parts[1].toLongOrNull() ?: return@mapNotNull null))
        }.toMap()
        set(value) = prefs.edit {
            if (value.isEmpty()) remove(DISMISSALS) else putStringSet(DISMISSALS, value.map { (key, times) -> "${times.first}|${times.second}|$key" }.toSet())
        }

    /** The watch's Do Not Disturb as last seen, and when it became so ([WatchDnd]); null before the first look. */
    var dndLast: Boolean?
        get() = if (prefs.contains(DND_LAST)) prefs.getBoolean(DND_LAST, false) else null
        set(value) = prefs.edit { if (value == null) remove(DND_LAST) else putBoolean(DND_LAST, value) }

    var dndChangedAt: Long
        get() = prefs.getLong(DND_CHANGED_AT, 0)
        set(value) = prefs.edit { putLong(DND_CHANGED_AT, value) }

    /** A device bonded for a pairing under way: its bond goes if the pairing never finishes (review, 17 Dec 2026). */
    var pendingBond: String?
        get() = prefs.getString(PENDING_BOND, null)
        set(value) = prefs.edit { if (value == null) remove(PENDING_BOND) else putString(PENDING_BOND, value) }

    /** The LE I/O capability "none" was set once (D49 A): never again, whatever the stack's cache says (review). */
    var ioCapabilitySet: Boolean
        get() = prefs.getBoolean(IO_SET, false)
        set(value) = prefs.edit { putBoolean(IO_SET, value) }

    /** Forgets the phone; the watch's switches stay. */
    fun clearPhone(removedOnPhone: Boolean) = prefs.edit {
        remove(KEY)
        remove(ADDRESS)
        remove(NAME)
        remove(LAST_SEEN)
        putBoolean(REMOVED, removedOnPhone)
    }

    private companion object {
        const val KEY = "phone_key"
        const val ADDRESS = "phone_address"
        const val NAME = "phone_name"
        const val LAST_SEEN = "last_seen"
        const val REMOVED = "removed_on_phone"
        const val PENDING_BOND = "pending_bond"
        const val IO_SET = "io_capability_set"
        const val DISMISSALS = "pending_dismissals"
        const val DND_LAST = "dnd_last"
        const val DND_CHANGED_AT = "dnd_changed_at"
    }
}
