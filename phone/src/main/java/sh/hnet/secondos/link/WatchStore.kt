package sh.hnet.secondos.link

import android.content.Context
import android.util.Base64
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.MutablePreferences
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.intPreferencesKey
import androidx.datastore.preferences.core.longPreferencesKey
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map

private val Context.watchData: DataStore<Preferences> by preferencesDataStore("watch")

/** The added watch as the phone remembers it: the association, the watch's key, and what it last reported. */
data class WatchRecord(
    val associationId: Int,
    /** The association's Bluetooth address, as the system's dialog found the watch: presence before Android 16 uses it. */
    val address: String,
    /** The bonded watch's address, for connecting (the address the system lists the bond under, LOGIKA-2 §12). */
    val deviceAddress: String,
    val watchKey: ByteArray,
    val name: String?,
    val model: String?,
    val manufacturer: String?,
    val systemVersion: String?,
    /** When the link was last up (ms since the epoch), or 0. */
    val lastSeen: Long,
    /** The watch said it forgot this phone, or refused it as unknown (SPEC §4.7.4). */
    val forgottenByWatch: Boolean,
    /**
     * Which watch this is, as the watch says (`OptionKeys.ABOUT_ID`: a digest of its serial number, not the number):
     * what is kept by watch – its settings' backup – is kept under it. Null until the watch has said, or for one
     * that doesn't.
     */
    val watchId: String? = null,
) {
    override fun equals(other: Any?) = other is WatchRecord && associationId == other.associationId && address == other.address && deviceAddress == other.deviceAddress &&
        watchKey.contentEquals(other.watchKey) && name == other.name && model == other.model && manufacturer == other.manufacturer &&
        systemVersion == other.systemVersion && lastSeen == other.lastSeen && forgottenByWatch == other.forgottenByWatch && watchId == other.watchId

    override fun hashCode() = associationId
}

/** The phone's record of its one watch (one watch at a time, SPEC §4.8). No backup: [sh.hnet.secondos.link.KeyVault]'s rule. */
class WatchStore(private val context: Context) {
    val watch: Flow<WatchRecord?> = context.watchData.data.map { read(it) }

    suspend fun current(): WatchRecord? = watch.first()

    suspend fun save(record: WatchRecord) {
        context.watchData.edit { write(it, record) }
    }

    private fun write(prefs: MutablePreferences, record: WatchRecord) {
        prefs.let {
            it[ASSOCIATION] = record.associationId
            it[ADDRESS] = record.address
            it[DEVICE_ADDRESS] = record.deviceAddress
            it[KEY] = Base64.encodeToString(record.watchKey, Base64.NO_WRAP)
            record.name?.let { v -> it[NAME] = v } ?: it.remove(NAME)
            record.model?.let { v -> it[MODEL] = v } ?: it.remove(MODEL)
            record.manufacturer?.let { v -> it[MANUFACTURER] = v } ?: it.remove(MANUFACTURER)
            record.systemVersion?.let { v -> it[SYSTEM_VERSION] = v } ?: it.remove(SYSTEM_VERSION)
            it[LAST_SEEN] = record.lastSeen
            it[FORGOTTEN] = record.forgottenByWatch
            record.watchId?.let { v -> it[WATCH_ID] = v } ?: it.remove(WATCH_ID)
        }
    }

    /** Changes the stored record in one write; nothing when there is none (review: no record brought back after forgetting). */
    suspend fun update(change: (WatchRecord) -> WatchRecord) {
        context.watchData.edit { prefs ->
            val record = read(prefs) ?: return@edit
            write(prefs, change(record))
        }
    }

    suspend fun clear() {
        context.watchData.edit { it.clear() }
    }

    private fun read(p: Preferences): WatchRecord? {
        val id = p[ASSOCIATION] ?: return null
        val address = p[ADDRESS] ?: return null
        val key = p[KEY]?.let { Base64.decode(it, Base64.NO_WRAP) } ?: return null
        return WatchRecord(id, address, p[DEVICE_ADDRESS] ?: address, key, p[NAME], p[MODEL], p[MANUFACTURER], p[SYSTEM_VERSION], p[LAST_SEEN] ?: 0L, p[FORGOTTEN] ?: false, p[WATCH_ID])
    }

    private companion object {
        val ASSOCIATION = intPreferencesKey("association_id")
        val ADDRESS = stringPreferencesKey("address")
        val DEVICE_ADDRESS = stringPreferencesKey("device_address")
        val KEY = stringPreferencesKey("watch_key")
        val NAME = stringPreferencesKey("name")
        val MODEL = stringPreferencesKey("model")
        val MANUFACTURER = stringPreferencesKey("manufacturer")
        val SYSTEM_VERSION = stringPreferencesKey("system_version")
        val LAST_SEEN = longPreferencesKey("last_seen")
        val FORGOTTEN = booleanPreferencesKey("forgotten_by_watch")
        val WATCH_ID = stringPreferencesKey("watch_id")
    }
}
