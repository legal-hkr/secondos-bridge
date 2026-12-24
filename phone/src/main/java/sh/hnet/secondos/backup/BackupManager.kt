package sh.hnet.secondos.backup

import android.content.Context
import android.net.Uri
import android.provider.DocumentsContract
import android.os.SystemClock
import android.provider.OpenableColumns
import androidx.core.content.edit
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.mapNotNull
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.withContext
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull
import sh.hnet.secondos.BuildConfig
import sh.hnet.secondos.health.HealthRelay
import sh.hnet.secondos.link.LinkState
import sh.hnet.secondos.link.WatchKeptStyles
import sh.hnet.secondos.link.WatchLink
import sh.hnet.secondos.link.WatchRecord
import sh.hnet.secondos.link.checked
import sh.hnet.secondos.notifications.AppChoices
import sh.hnet.secondos.notifications.QuickReplyRules
import sh.hnet.secondos.notifications.QuickReplyStore
import sh.hnet.secondos.protocol.wire.FacesState
import sh.hnet.secondos.protocol.wire.KeptStyle
import sh.hnet.secondos.protocol.wire.KeptStyleSet
import sh.hnet.secondos.protocol.wire.OptionValue
import sh.hnet.secondos.protocol.wire.OptionChoices
import java.io.IOException
import java.time.Instant

/**
 * Backup and restore (SPEC §4.12.4), as the family's (News's `BackupManager`): writes the user's choices to a file
 * they picked, and reads one back. A restore replaces them; the watch gets the quick replies at once and the app
 * choices apply to what is posted from then on. The watch's own settings have a backup of their own (LOGIKA-5),
 * made from and restored to the connected watch. Nothing is logged.
 */
class BackupManager(private val context: Context, private val choices: AppChoices, private val replies: QuickReplyStore, private val health: HealthRelay, private val link: WatchLink, scope: CoroutineScope) {
    private val resolver = context.contentResolver
    private val stamps = context.getSharedPreferences("stamps", Context.MODE_PRIVATE)
    private val _lastBackup = MutableStateFlow(stamps.getLong(LAST_BACKUP, 0L).takeIf { it > 0 })

    /** When the last backup was saved on this phone; null before the first. Not a setting. */
    val lastBackup: StateFlow<Long?> = _lastBackup.asStateFlow()

    /** Counts the watches' backups made in this process: [lastWatchBackup] reads its date again. */
    private val watchBackups = MutableStateFlow(0)

    /**
     * When this watch's settings were last backed up on this phone ([createWatch]): noted by which watch it is
     * (owner's D87), so a watch added again has its date back and another watch has its own.
     */
    val lastWatchBackup: StateFlow<Long?> = combine(watchBackups, link.record) { _, watch ->
        watch?.let { stamps.getLong(watchStamp(it), 0L).takeIf { stamp -> stamp > 0 } }
    }.stateIn(scope, SharingStarted.Eagerly, null)

    /** Under which name a watch's last backup is noted: by the watch's identifier; by its association for a watch that doesn't say which it is. */
    private fun watchStamp(watch: WatchRecord): String = LAST_WATCH_BACKUP + "_" + (watch.watchId ?: "association_${watch.associationId}")

    private val restoring = Mutex()
    private val _restoringWatch = MutableStateFlow(false)

    /** The watch's settings are being restored: the page says so and takes no other backup or restore of the watch meanwhile. */
    val restoringWatch: StateFlow<Boolean> = _restoringWatch.asStateFlow()

    sealed interface Created {
        data class Saved(val fileName: String) : Created
        data class Failed(val fileName: String, val details: String) : Created

        /** The watch's backup, without the watch to make it from. */
        data object NoWatch : Created
    }

    /** A picked file: checked ([check]), or not readable at all ([check] null, with [details]). */
    data class Picked(val fileName: String, val check: BackupCheck?, val details: String? = null)

    suspend fun create(uri: Uri): Created = write(
        uri,
        noted = { now ->
            stamps.edit { putLong(LAST_BACKUP, now) }
            _lastBackup.value = now
        },
    ) { Backup.encode(snapshot()) }

    /**
     * The watch is there to make a backup from or restore one to: connected, and its options heard in this session –
     * the link is up a moment before the watch's first report, and what was heard before it went is no longer
     * known to hold (review). Waits that moment out.
     */
    suspend fun watchReady(): Boolean {
        if (link.state.value != LinkState.Connected) return false
        return withTimeoutOrNull(READY_WAIT_MS) {
            combine(link.state, link.optionsReport) { state, report -> if (state != LinkState.Connected) false else if (report.fresh) true else null }.filterNotNull().first()
        } ?: false
    }

    /**
     * The watch's faces as it says them in this session, or null for a watch that tells nothing of them. The watch
     * sends its faces after its options, a moment later: a watch that speaks of faces is given that moment (review).
     */
    private suspend fun facesNow(): FacesState? {
        if (link.facesSpoken.value != true) return null
        return withTimeoutOrNull(READY_WAIT_MS) {
            combine(link.state, link.faces) { state, faces -> if (state != LinkState.Connected) false else if (faces?.fresh == true) true else null }.filterNotNull().first()
        }?.let { ready -> link.faces.value?.takeIf { ready && it.fresh }?.state }
    }

    /**
     * The styles the watch keeps for its faces, as it says now – asked for here: they are for a backup, not followed.
     * Null for a watch that doesn't tell them (a SecondOS from before), or didn't in time.
     */
    private suspend fun keptStylesNow(): List<KeptStyle>? {
        if (!link.faceStylesKept.value) return null
        val token = link.askKeptStyles() ?: return null
        return keptStyles(READY_WAIT_MS) { it.token >= token }
    }

    /**
     * The styles the watch keeps for its faces once it has named them as [until] wants, fetched: named, they are a
     * blob to ask for. Null when it didn't within [waitMs], couldn't say them, or the link went.
     */
    private suspend fun keptStyles(waitMs: Long, until: (WatchKeptStyles) -> Boolean): List<KeptStyle>? = withTimeoutOrNull(waitMs) {
        val (state, heard) = combine(link.state, link.keptStyles) { state, kept -> state to kept }.first { (state, kept) -> state != LinkState.Connected || (kept != null && until(kept)) }
        if (state != LinkState.Connected) return@withTimeoutOrNull null
        val hash = heard?.hash ?: return@withTimeoutOrNull null
        KeptStyleSet.decode(blob(hash))?.checked()?.styles
    }

    /** What the watch has under [hash], asked of it unless it is here; waits for as long as it takes to come. */
    private suspend fun blob(hash: String): ByteArray {
        link.blobs.want(hash)
        return link.blobs.arrivals.mapNotNull { link.blobs.get(hash) }.first()
    }

    /** What the watch's options of several texts take ([WatchBackup.lists]), by their keys: without one it didn't say in time. */
    private suspend fun offered(options: List<OptionValue>): Map<String, Set<String>> = options.mapNotNull { option ->
        val hash = option.choicesHash ?: return@mapNotNull null
        val choices = withTimeoutOrNull(READY_WAIT_MS) { OptionChoices.decode(blob(hash)) } ?: return@mapNotNull null
        option.key to choices.choices.map { it.value }.toSet()
    }.toMap()

    /**
     * The watch's settings to a file (LOGIKA-5, D84–D85), as the connected watch reports them now. Without the watch
     * or with nothing to keep, no file: the one the picker made isn't left behind empty, and a backup of nothing
     * would look whole (as the family's data backups).
     */
    suspend fun createWatch(uri: Uri): Created {
        val ready = watchReady()
        val options = if (ready) WatchBackup.snapshot(link.options.value) else emptyList()
        // Taken with the options, as the watch says now: not later, when the file is being written (review)
        val faces = if (ready) facesNow()?.let { state -> WatchBackup.faces(state, keptStylesNow()) } else null
        val watch = link.record.value
        if (options.isEmpty() || watch == null) {
            withContext(Dispatchers.IO) { removeDocument(uri) }
            return Created.NoWatch
        }
        return write(
            uri,
            noted = { now ->
                stamps.edit { putLong(watchStamp(watch), now) }
                watchBackups.update { it + 1 }
            },
        ) {
            Backup.encode(
                WatchBackupFile(
                    appVersion = BuildConfig.VERSION_NAME.removePrefix("v"),
                    appVersionCode = BuildConfig.VERSION_CODE.toLong(),
                    createdAt = Instant.now().toString(),
                    watchId = watch.watchId,
                    watchName = watch.name,
                    watchModel = listOfNotNull(watch.manufacturer, watch.model).joinToString(" ").takeIf { it.isNotEmpty() },
                    watchSystem = watch.systemVersion,
                    options = options,
                    // A watch that tells nothing of its faces has none in its backup
                    faces = faces,
                ),
            )
        }
    }

    /** How restoring the watch's settings ended. */
    sealed interface WatchRestored {
        /** [restored] of the backup's [total] options and faces are on the watch as the backup has them; [left]: the others, by key or name. */
        data class Done(val restored: Int, val total: Int, val left: List<String>) : WatchRestored

        /** The backup has nothing a watch's backup keeps. */
        data object Nothing : WatchRestored

        /** No watch to restore to: nothing was sent. */
        data object NotConnected : WatchRestored

        /** The link went after the changes had left: what the watch took isn't known. */
        data object ConnectionLost : WatchRestored
    }

    /**
     * Sets the connected watch's options, faces and the faces' styles as [backup] has them (D86; faces SPEC §8): each one this watch has
     * and takes, the others left and named. One restore at a time, and to its end whatever becomes of the screen that asked – a recreated
     * page (dark theme, font size) must not leave the watch with the brightness mode changed and its level not
     * (review).
     */
    suspend fun restoreWatch(backup: WatchBackupFile): WatchRestored = withContext(NonCancellable) {
        restoring.withLock {
            _restoringWatch.value = true
            try {
                restoreNow(backup)
            } finally {
                _restoringWatch.value = false
            }
        }
    }

    private suspend fun restoreNow(backup: WatchBackupFile): WatchRestored {
        if (!watchReady()) return WatchRestored.NotConnected
        val options = link.options.value
        val plan = WatchBackup.plan(backup, options, offered(WatchBackup.lists(backup, options)))
        val facesBefore = facesNow()
        val faces = WatchBackup.facesPlan(backup.faces, facesBefore)
        // The styles the watch keeps now, asked for only when the backup has any to say
        val keptBefore = if (backup.faces?.styles == true && facesBefore != null) keptStylesNow() else null
        // Not said because the link went meanwhile: that is no watch to restore to, not a watch that doesn't tell them (review)
        if (link.state.value != LinkState.Connected) return WatchRestored.NotConnected
        val styles = WatchBackup.stylesPlan(backup.faces, facesBefore, keptBefore)
        if (plan.wanted.isEmpty() && plan.left.isEmpty() && faces.wanted == 0 && faces.left.isEmpty() && styles.wanted.isEmpty() && styles.left.isEmpty()) return WatchRestored.Nothing
        if (plan.changes.isNotEmpty()) {
            val before = link.optionsReport.value.number
            if (!link.setOptions(plan.changes)) return WatchRestored.NotConnected
            // The watch answers every change with its options. Waited for until it has them all as asked; once every
            // change is answered, only while it still speaks – a report of its own may have stood in for an answer,
            // and a language change takes it a few seconds (review)
            val deadline = SystemClock.elapsedRealtime() + RESTORE_WAIT_MS
            while (WatchBackup.missing(plan.wanted, link.options.value).isNotEmpty()) {
                if (link.state.value != LinkState.Connected) return WatchRestored.ConnectionLost
                val seen = link.optionsReport.value.number
                val answered = seen >= before + plan.changes.size
                val wait = minOf(if (answered) RESTORE_QUIET_MS else RESTORE_WAIT_MS, deadline - SystemClock.elapsedRealtime())
                if (wait <= 0) break
                withTimeoutOrNull(wait) {
                    combine(link.optionsReport, link.state) { report, state -> report.number != seen || state != LinkState.Connected }.first { it }
                } ?: break
            }
        }
        // The faces (faces SPEC §8): the current one first – the face that was on the watch can then be hidden. The
        // watch counts the choices it took, so the state that answers the last one is known; after it the watch is
        // heard until the chosen face runs or doesn't, and while something else isn't as asked and it still speaks
        var asked: Int? = null
        // Nothing has left the phone yet when the options had nothing to change: no watch, not a link lost midway (review)
        val gone = if (plan.changes.isEmpty()) WatchRestored.NotConnected else WatchRestored.ConnectionLost
        faces.current?.let { asked = link.setFace(it) ?: return gone }
        for (face in faces.visible) asked = link.setFaceVisible(face.id, face.visible) ?: return WatchRestored.ConnectionLost
        asked?.let { last ->
            val deadline = SystemClock.elapsedRealtime() + RESTORE_WAIT_MS
            while (link.state.value == LinkState.Connected) {
                val heard = link.faces.value
                val now = heard?.takeIf { it.fresh }?.state
                val settled = WatchBackup.facesSettled(faces, now, last)
                if (settled && WatchBackup.facesMissing(faces, now).isEmpty()) break
                val wait = minOf(if (settled) RESTORE_QUIET_MS else RESTORE_WAIT_MS, deadline - SystemClock.elapsedRealtime())
                if (wait <= 0) break
                withTimeoutOrNull(wait) {
                    combine(link.faces, link.state) { faces, state -> faces !== heard || state != LinkState.Connected }.first { it }
                } ?: break
            }
        }
        // The faces' styles last, with the face that is to be on the watch on it: that one takes its style at once,
        // the others have theirs kept for when they are next chosen. The watch counts the styles it was given, and
        // names what it keeps after each: what it keeps once it has counted the last is its word on them
        var keptAfter = keptBefore
        if (styles.set.isNotEmpty()) {
            var last = 0
            for (style in styles.set) last = link.setKeptStyle(style.id, style.values) ?: return if (plan.changes.isEmpty() && asked == null && last == 0) WatchRestored.NotConnected else WatchRestored.ConnectionLost
            keptAfter = keptStyles(RESTORE_WAIT_MS) { it.answered >= last }
            // A face slow to take its style – it had only just started – has it a moment after the watch answered
            // that it doesn't: what isn't kept as asked is asked about once more (review)
            if (link.state.value == LinkState.Connected && WatchBackup.stylesMissing(styles, keptAfter, link.faces.value?.state).isNotEmpty()) {
                delay(RESTORE_QUIET_MS)
                keptStylesNow()?.let { keptAfter = it }
            }
        }
        val count = WatchBackup.count(plan, faces, styles, link.options.value, link.faces.value?.state, keptAfter)
        if (count.left.size > plan.left.size + faces.left.size + styles.left.size && link.state.value != LinkState.Connected) return WatchRestored.ConnectionLost
        return WatchRestored.Done(count.restored, count.total, count.left)
    }

    /** Writes what [text] gives to the picked file; [noted] then takes when, to keep as the last backup's date. */
    private suspend fun write(uri: Uri, noted: (Long) -> Unit, text: suspend () -> String): Created = withContext(Dispatchers.IO) {
        val fileName = displayName(uri) ?: uri.lastPathSegment.orEmpty()
        try {
            val content = text()
            (resolver.openOutputStream(uri, "wt") ?: throw IOException("No output")).use { it.write(content.toByteArray()) }
            noted(System.currentTimeMillis())
            Created.Saved(fileName)
        } catch (e: CancellationException) {
            // Not a failure: the caller went away (the family's, from Keyboard)
            throw e
        } catch (e: IOException) {
            removeDocument(uri)
            Created.Failed(fileName, e.javaClass.simpleName + (e.message?.let { ": $it" } ?: ""))
        } catch (e: RuntimeException) {
            removeDocument(uri)
            // SecurityException, and whatever a document provider throws across to its caller (review)
            Created.Failed(fileName, e.javaClass.simpleName)
        }
    }

    /** The file the picker made, when nothing was written to it; one picked to be written over and left whole is the user's older backup (the family's, from Keyboard). */
    private fun removeDocument(uri: Uri) {
        val size = runCatching { resolver.query(uri, arrayOf(OpenableColumns.SIZE), null, null, null)?.use { if (it.moveToFirst() && !it.isNull(0)) it.getLong(0) else null } }.getOrNull()
        if (size != 0L) return
        try {
            DocumentsContract.deleteDocument(resolver, uri)
        } catch (_: Exception) {
            // A provider that doesn't delete: the empty file stays, nothing more to be done about it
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
    ) && health.restore(backup.settings.healthConnect ?: false)

    private suspend fun snapshot(): BackupFile {
        val current = choices.state.filterNotNull().first()
        return BackupFile(
            appVersion = BuildConfig.VERSION_NAME.removePrefix("v"),
            appVersionCode = BuildConfig.VERSION_CODE.toLong(),
            createdAt = Instant.now().toString(),
            settings = BackupSettings(dndTogether = current.dndTogether, healthConnect = health.state.filterNotNull().first().wanted),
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
        const val LAST_WATCH_BACKUP = "last_watch_backup"


        /** How long the watch's first report of a session is waited for. */
        const val READY_WAIT_MS = 5_000L

        /** How long the watch has to answer a restore's changes, and how long it may be silent once it has answered them all. */
        const val RESTORE_WAIT_MS = 20_000L
        const val RESTORE_QUIET_MS = 3_000L

        /** Far above any real backup: a few hundred package names and fifty short replies. */
        const val MAX_BYTES = 1_048_576
    }
}
