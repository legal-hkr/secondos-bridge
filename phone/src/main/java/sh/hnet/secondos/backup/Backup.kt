package sh.hnet.secondos.backup

import kotlinx.serialization.Serializable
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonObject

/**
 * SecondOS's backup file (SPEC §4.12.4), shaped as the family's (News's): what the user chose in the app – the apps
 * switched off, Do Not Disturb shared with the watch, the quick replies in their order, Health Connect on or off. Never the watch: no keys, no
 * association, no addresses, nothing of a notification; the watch's options have a file of their own ([WatchBackupFile]). Not the app language either, as
 * in the family. Pure Kotlin, so the format is unit-tested.
 */
@Serializable
data class BackupFile(
    val format: String = FORMAT,
    val formatVersion: Int = FORMAT_VERSION,
    val appVersion: String,
    val appVersionCode: Long,
    /** ISO 8601, UTC. */
    val createdAt: String,
    val settings: BackupSettings = BackupSettings(),
    /** The apps whose notifications don't go to the watch, by package name. */
    val appsOff: List<String> = emptyList(),
    /** Absent (a backup from before they existed): a restore leaves the replies as they are. */
    val quickReplies: List<String>? = null,
) {
    companion object {
        const val FORMAT = "sh.hnet.secondos.backup"
        const val FORMAT_VERSION = 1
    }
}

/** Every setting may be absent (a backup from before it existed): a restore then leaves the default. */
@Serializable
data class BackupSettings(
    val dndTogether: Boolean? = null,
    /** Writing the watch's health data to Health Connect, as chosen; restored on a phone that hasn't given the permissions, it shows as on without them. */
    val healthConnect: Boolean? = null,
)

/** What a picked file turned out to be, before anything changes. */
sealed interface BackupCheck {
    data class Valid(val backup: BackupFile) : BackupCheck

    /** A backup of the watch's settings ([WatchBackupFile]): restored to the connected watch. */
    data class Watch(val backup: WatchBackupFile) : BackupCheck

    /** Not JSON, or JSON of something else. */
    data class NotOurs(val details: String) : BackupCheck

    /** Made by a later version of the app with a format this one doesn't know. */
    data class Newer(val formatVersion: Int) : BackupCheck
}

object Backup {
    /** Lenient on what it reads (unknown fields from later versions within the format), plain on what it writes. */
    val json = Json {
        ignoreUnknownKeys = true
        prettyPrint = true
        prettyPrintIndent = "  "
        encodeDefaults = true
        explicitNulls = false
    }

    fun encode(backup: BackupFile): String = json.encodeToString(BackupFile.serializer(), backup)

    fun encode(backup: WatchBackupFile): String = json.encodeToString(WatchBackupFile.serializer(), backup)

    /** Checks [text] in order: JSON at all, our format, a version we read, then the content. */
    fun check(text: String): BackupCheck {
        val root = try {
            json.parseToJsonElement(text).jsonObject
        } catch (e: SerializationException) {
            return BackupCheck.NotOurs(e.message ?: "Not JSON")
        } catch (e: IllegalArgumentException) {
            return BackupCheck.NotOurs(e.message ?: "Not a JSON object")
        }
        // The app's backup or the watch's: told apart by the format, as the family's two backups are
        val watch = when (root.string("format")) {
            BackupFile.FORMAT -> false
            WatchBackupFile.FORMAT -> true
            else -> return BackupCheck.NotOurs("format: ${root.string("format") ?: "absent"}")
        }
        // A primitive only: an array or an object there is somebody else's file, not a crash (review)
        val version = (root["formatVersion"] as? JsonPrimitive)?.intOrNull?.takeIf { it >= 1 } ?: return BackupCheck.NotOurs("formatVersion absent")
        if (version > (if (watch) WatchBackupFile.FORMAT_VERSION else BackupFile.FORMAT_VERSION)) return BackupCheck.Newer(version)
        return try {
            if (watch) BackupCheck.Watch(json.decodeFromJsonElement(WatchBackupFile.serializer(), root)) else BackupCheck.Valid(json.decodeFromJsonElement(BackupFile.serializer(), root))
        } catch (e: SerializationException) {
            BackupCheck.NotOurs(e.message ?: "Malformed backup")
        } catch (e: IllegalArgumentException) {
            BackupCheck.NotOurs(e.message ?: "Malformed backup")
        }
    }

    private fun JsonObject.string(key: String): String? = (this[key] as? JsonPrimitive)?.contentOrNull

    /**
     * The apps switched off as a restore takes them: package names only (letters, digits, dots and underscores, as
     * Android allows; one word too, for the system's own is "android"), each once, and no more than a phone could hold – a file is whatever someone put in it.
     */
    fun appsOff(backup: BackupFile): Set<String> =
        backup.appsOff.asSequence().map { it.trim() }.filter { it.length <= MAX_PACKAGE_NAME && PACKAGE_NAME.matches(it) }.take(MAX_APPS).toSet()

    private val PACKAGE_NAME = Regex("[A-Za-z][A-Za-z0-9_]*(\\.[A-Za-z][A-Za-z0-9_]*)*")
    private const val MAX_PACKAGE_NAME = 255
    private const val MAX_APPS = 5000
}
