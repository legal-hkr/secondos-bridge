package sh.hnet.secondos.backup

import android.content.Context
import android.net.Uri
import android.provider.OpenableColumns
import androidx.core.content.edit
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withContext
import sh.hnet.secondos.BuildConfig
import sh.hnet.secondos.notifications.AppChoices
import sh.hnet.secondos.notifications.QuickReplyRules
import sh.hnet.secondos.notifications.QuickReplyStore
import java.io.IOException
import java.time.Instant

/**
 * Backup and restore (SPEC §4.12.4), as the family's (News's `BackupManager`): writes the user's choices to a file
 * they picked, and reads one back. A restore replaces them; the watch gets the quick replies at once and the app
 * choices apply to what is posted from then on. Nothing is logged.
 */
class BackupManager(private val context: Context, private val choices: AppChoices, private val replies: QuickReplyStore) {
    private val resolver = context.contentResolver
    private val stamps = context.getSharedPreferences("stamps", Context.MODE_PRIVATE)
    private val _lastBackup = MutableStateFlow(stamps.getLong(LAST_BACKUP, 0L).takeIf { it > 0 })

    /** When the last backup was saved on this phone; null before the first. Not a setting. */
    val lastBackup: StateFlow<Long?> = _lastBackup.asStateFlow()

    sealed interface Created {
        data class Saved(val fileName: String) : Created
        data class Failed(val fileName: String, val details: String) : Created
    }

    /** A picked file: checked ([check]), or not readable at all ([check] null, with [details]). */
    data class Picked(val fileName: String, val check: BackupCheck?, val details: String? = null)

    suspend fun create(uri: Uri): Created = withContext(Dispatchers.IO) {
        val fileName = displayName(uri) ?: uri.lastPathSegment.orEmpty()
        try {
            val text = Backup.encode(snapshot())
            (resolver.openOutputStream(uri, "wt") ?: throw IOException("No output")).use { it.write(text.toByteArray()) }
            val now = System.currentTimeMillis()
            stamps.edit { putLong(LAST_BACKUP, now) }
            _lastBackup.value = now
            Created.Saved(fileName)
        } catch (e: IOException) {
            Created.Failed(fileName, e.javaClass.simpleName + (e.message?.let { ": $it" } ?: ""))
        } catch (e: RuntimeException) {
            // SecurityException, and whatever a document provider throws across to its caller (review)
            Created.Failed(fileName, e.javaClass.simpleName)
        }
    }

    /** Reads the picked file once and checks it; nothing changes yet. */
    suspend fun read(uri: Uri): Picked = withContext(Dispatchers.IO) {
        val fileName = displayName(uri) ?: uri.lastPathSegment.orEmpty()
        try {
            val bytes = (resolver.openInputStream(uri) ?: throw IOException("No input")).use { input ->
                val read = input.readNBytes(MAX_BYTES + 1)
                if (read.size > MAX_BYTES) return@withContext Picked(fileName, BackupCheck.NotOurs("Larger than ${MAX_BYTES / 1024} KB"))
                read
            }
            Picked(fileName, Backup.check(bytes.toString(Charsets.UTF_8)))
        } catch (e: IOException) {
            Picked(fileName, null, e.javaClass.simpleName + (e.message?.let { ": $it" } ?: ""))
        } catch (e: RuntimeException) {
            Picked(fileName, null, e.javaClass.simpleName)
        }
    }

    /**
     * Replaces the user's choices with the backup's; what a backup doesn't say stays at its default, or as it is (the
     * replies). False when it couldn't be written.
     */
    suspend fun restore(backup: BackupFile): Boolean = choices.restore(
        disabled = Backup.appsOff(backup),
        dndTogether = backup.settings.dndTogether ?: true,
        replies = backup.quickReplies?.let(QuickReplyRules::sanitize),
    )

    private suspend fun snapshot(): BackupFile {
        val current = choices.state.filterNotNull().first()
        return BackupFile(
            appVersion = BuildConfig.VERSION_NAME.removePrefix("v"),
            appVersionCode = BuildConfig.VERSION_CODE.toLong(),
            createdAt = Instant.now().toString(),
            settings = BackupSettings(dndTogether = current.dndTogether),
            appsOff = current.disabled.sorted(),
            quickReplies = replies.state.filterNotNull().first(),
        )
    }

    private fun displayName(uri: Uri): String? = try {
        resolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { cursor ->
            if (cursor.moveToFirst()) cursor.getString(0) else null
        }
    } catch (_: Exception) {
        null
    }

    private companion object {
        const val LAST_BACKUP = "last_backup"

        /** Far above any real backup: a few hundred package names and fifty short replies. */
        const val MAX_BYTES = 1_048_576
    }
}
