@file:OptIn(ExperimentalMaterial3ExpressiveApi::class)

package sh.hnet.secondos.ui.settings

import android.content.Context
import android.net.Uri
import android.text.format.DateUtils
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.size
import androidx.compose.material3.ExperimentalMaterial3ExpressiveApi
import androidx.compose.material3.ListItemShapes
import androidx.compose.material3.LoadingIndicator
import androidx.compose.material3.SegmentedListItem
import androidx.compose.material3.SnackbarDuration
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.fromHtml
import androidx.compose.ui.unit.dp
import androidx.core.text.htmlEncode
import androidx.compose.runtime.collectAsState
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import sh.hnet.secondos.SecondOSApplication
import sh.hnet.secondos.R
import sh.hnet.secondos.backup.BackupCheck
import sh.hnet.secondos.backup.BackupManager
import sh.hnet.secondos.backup.WatchBackup
import sh.hnet.secondos.link.LinkState
import sh.hnet.secondos.ui.components.ConfirmDestructiveDialog
import sh.hnet.secondos.ui.components.ErrorDetails
import sh.hnet.secondos.ui.components.ErrorDetailsDialog
import sh.hnet.secondos.ui.components.RowIcon
import sh.hnet.secondos.ui.components.SettingsDescription
import sh.hnet.secondos.ui.components.SettingsGroup
import sh.hnet.secondos.ui.components.SettingsPage
import sh.hnet.secondos.ui.components.boldNamesResource
import sh.hnet.secondos.ui.components.reportFailure
import sh.hnet.secondos.ui.components.settingsRowColors
import sh.hnet.secondos.ui.watch.NotConnectedLine
import java.text.SimpleDateFormat
import java.time.Instant
import java.util.Date
import java.util.Locale

/** The picker's types for a backup: JSON plus what files often arrive as. */
private val BACKUP_MIME_TYPES = arrayOf("application/json", "application/octet-stream", "text/plain")

/** "20261218_142005": when a backup's file is made, in its name. */
private fun backupStamp(): String = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date())

/** "secondos_backup_20261218_142005.json", as the family names its backups; a watch's settings by [WatchBackup.fileName], with which watch. */
private fun backupFileName(): String = "secondos_backup_${backupStamp()}.json"

/** "14 Nov 2026, 14:20" in the app's language. */
private fun backupDate(context: Context, millis: Long): String = DateUtils.formatDateTime(
    context, millis,
    DateUtils.FORMAT_SHOW_DATE or DateUtils.FORMAT_SHOW_YEAR or DateUtils.FORMAT_ABBREV_MONTH or DateUtils.FORMAT_SHOW_TIME,
)

/** A backup's ISO date as [backupDate], or as written when it can't be read. */
private fun backupDate(context: Context, iso: String): String = runCatching { backupDate(context, Instant.parse(iso).toEpochMilli()) }.getOrDefault(iso)

/**
 * Restoring from a file (SPEC §4.12.4; the family's, from News and Keyboard): the picker, the check of the picked
 * file, the confirmation with what the file brings, then the restore. The app's backup and a watch's are told apart
 * by the file itself (LOGIKA-5); each is restored where it is made – the app's in Settings, the [watch]'s in that
 * watch's settings – and the other kind picked there says where it belongs. Errors come as a snackbar with Show.
 */
class RestoreAction internal constructor(val pick: () -> Unit)

@Composable
fun rememberRestoreAction(snackbars: SnackbarHostState, messageScope: CoroutineScope, watch: Boolean = false, onRestored: () -> Unit = {}): RestoreAction {
    val context = LocalContext.current
    val app = context.applicationContext as SecondOSApplication
    // The picked file is kept, not what was read from it: a recreated screen reads it again and asks again (the family's, from Keyboard)
    var pendingUri by rememberSaveable { mutableStateOf<Uri?>(null) }
    var pending by remember { mutableStateOf<BackupManager.Picked?>(null) }
    var errorShown by rememberSaveable(stateSaver = ErrorDetails.saver) { mutableStateOf(null) }
    val notOurs = stringResource(R.string.error_backup_not_ours)
    val newer = stringResource(R.string.error_backup_newer)
    val unreadable = stringResource(R.string.error_backup_unreadable)
    val restored = stringResource(R.string.msg_restored)
    val notRestored = stringResource(R.string.error_not_restored)
    val show = stringResource(R.string.button_show)
    val watchRestored = stringResource(R.string.msg_watch_restored)
    val watchRestoredPartly = stringResource(R.string.msg_watch_restored_partly)
    val watchAway = stringResource(R.string.error_watch_not_connected)
    val watchNothing = stringResource(R.string.msg_watch_nothing_to_restore)
    val watchLost = stringResource(R.string.error_watch_restore_lost)
    val record by app.link.record.collectAsState()
    val watchFileHere = stringResource(R.string.error_watch_backup_in_app)
    val appFileHere = stringResource(R.string.error_app_backup_in_watch)

    fun ask(picked: BackupManager.Picked, uri: Uri) {
        pending = picked
        pendingUri = uri
    }

    fun asked() {
        pending = null
        pendingUri = null
    }

    val picker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri: Uri? ->
        uri ?: return@rememberLauncherForActivityResult
        messageScope.launch {
            val picked = app.backup.read(uri)
            val name = picked.fileName.htmlEncode()
            when (val check = picked.check) {
                is BackupCheck.Valid -> if (!watch) ask(picked, uri) else messageScope.reportFailure(snackbars, AnnotatedString.fromHtml(appFileHere.format(name)).text, "format: ${check.backup.format}", show) { errorShown = it }
                is BackupCheck.Watch -> when {
                    !watch -> messageScope.reportFailure(snackbars, AnnotatedString.fromHtml(watchFileHere.format(name)).text, "format: ${check.backup.format}", show) { errorShown = it }
                    // The watch's settings go to the connected watch: without one there is nothing to ask about
                    app.link.state.value != LinkState.Connected -> messageScope.reportFailure(snackbars, watchAway, "Not connected", show) { errorShown = it }
                    else -> ask(picked, uri)
                }
                null -> messageScope.reportFailure(snackbars, AnnotatedString.fromHtml(unreadable.format(name)).text, picked.details.orEmpty(), show) { errorShown = it }
                is BackupCheck.NotOurs -> messageScope.reportFailure(snackbars, AnnotatedString.fromHtml(notOurs.format(name)).text, check.details, show) { errorShown = it }
                is BackupCheck.Newer -> messageScope.reportFailure(snackbars, newer, "formatVersion ${check.formatVersion}", show) { errorShown = it }
            }
        }
    }

    LaunchedEffect(pendingUri) {
        val uri = pendingUri ?: return@LaunchedEffect
        if (pending != null) return@LaunchedEffect
        val again = app.backup.read(uri)
        // Gone or changed since: nothing to ask
        if ((!watch && again.check is BackupCheck.Valid) || (watch && again.check is BackupCheck.Watch)) pending = again else pendingUri = null
    }

    val picked = pending
    val appBackup = (picked?.check as? BackupCheck.Valid)?.backup
    val watchBackup = (picked?.check as? BackupCheck.Watch)?.backup
    if (picked != null && appBackup != null) {
        ConfirmDestructiveDialog(
            icon = R.drawable.ic_settings_backup_restore,
            title = AnnotatedString(stringResource(R.string.title_restore_confirm)),
            confirmLabel = stringResource(R.string.button_restore),
            onConfirm = {
                asked()
                messageScope.launch {
                    if (!app.backup.restore(appBackup)) {
                        messageScope.reportFailure(snackbars, notRestored, "IOException", show) { errorShown = it }
                        return@launch
                    }
                    onRestored()
                    snackbars.currentSnackbarData?.dismiss()
                    snackbars.showSnackbar(restored, duration = SnackbarDuration.Short)
                }
            },
            onDismiss = { asked() },
        ) {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(boldNamesResource(R.string.msg_restore_from, picked.fileName, backupDate(context, appBackup.createdAt.take(40)), appBackup.appVersion.take(32)))
                Text(stringResource(R.string.msg_restore_summary))
                HealthSavingChange(appBackup.settings.healthConnect ?: false)
            }
        }
    }
    if (picked != null && watchBackup != null) {
        // The watch's settings (LOGIKA-5, D86): to the connected watch, each option it has; what it didn't take is named
        ConfirmDestructiveDialog(
            icon = R.drawable.ic_settings_backup_restore,
            title = AnnotatedString(stringResource(R.string.title_restore_confirm)),
            confirmLabel = stringResource(R.string.button_restore),
            onConfirm = {
                asked()
                messageScope.launch {
                    when (val result = app.backup.restoreWatch(watchBackup)) {
                        BackupManager.WatchRestored.NotConnected -> messageScope.reportFailure(snackbars, watchAway, "Not connected", show) { errorShown = it }
                        BackupManager.WatchRestored.ConnectionLost -> messageScope.reportFailure(snackbars, watchLost, "The link went before the watch answered", show) { errorShown = it }
                        BackupManager.WatchRestored.Nothing -> messageScope.reportFailure(snackbars, watchNothing, "No option a watch backup keeps", show) { errorShown = it }
                        is BackupManager.WatchRestored.Done -> if (result.left.isEmpty()) {
                            snackbars.currentSnackbarData?.dismiss()
                            snackbars.showSnackbar(watchRestored, duration = SnackbarDuration.Short)
                        } else {
                            // The options' keys: what this watch doesn't have, or didn't take
                            messageScope.reportFailure(snackbars, watchRestoredPartly.format(result.restored, result.total), result.left.joinToString("\n"), show) { errorShown = it }
                        }
                    }
                }
            },
            onDismiss = { asked() },
        ) {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(boldNamesResource(R.string.msg_restore_from, picked.fileName, backupDate(context, watchBackup.createdAt.take(40)), watchBackup.appVersion.take(32)))
                // Another watch's backup can be restored – that is how settings move to a new watch – but not unawares (owner's D88)
                if (WatchBackup.ofAnother(watchBackup, record?.watchId)) {
                    val whose = (watchBackup.watchName ?: watchBackup.watchModel)?.trim()?.take(60)?.takeIf { it.isNotEmpty() }
                    Text(if (whose != null) boldNamesResource(R.string.msg_restore_watch_other, whose) else AnnotatedString(stringResource(R.string.msg_restore_watch_other_unnamed)))
                }
                Text(stringResource(R.string.msg_restore_watch_summary))
            }
        }
    }
    errorShown?.let { ErrorDetailsDialog(it) { errorShown = null } }

    return remember(picker) { RestoreAction { picker.launch(BACKUP_MIME_TYPES) } }
}

/** Writes a backup to the picked file: Saving… on its row only when it takes a moment, then a snackbar. */
private fun CoroutineScope.launchSave(
    uri: Uri,
    snackbars: SnackbarHostState,
    texts: SaveTexts,
    mark: (Boolean) -> Unit,
    onError: (ErrorDetails) -> Unit,
    write: suspend (Uri) -> BackupManager.Created,
) {
    val messageScope = this
    launch {
        val indicator = launch { delay(300); mark(true) }
        val result = write(uri)
        indicator.cancel()
        mark(false)
        when (result) {
            is BackupManager.Created.Saved -> {
                snackbars.currentSnackbarData?.dismiss()
                snackbars.showSnackbar(AnnotatedString.fromHtml(texts.saved.format(result.fileName.htmlEncode())).text, duration = SnackbarDuration.Short)
            }
            is BackupManager.Created.Failed -> messageScope.reportFailure(snackbars, AnnotatedString.fromHtml(texts.writeError.format(result.fileName.htmlEncode())).text, result.details, texts.show, onError)
            BackupManager.Created.NoWatch -> messageScope.reportFailure(snackbars, texts.watchAway, "Not connected, or no options heard from the watch", texts.show, onError)
        }
    }
}

/** The sentences [launchSave] says. */
private class SaveTexts(val saved: String, val writeError: String, val watchAway: String, val show: String)

@Composable
private fun saveTexts() = SaveTexts(
    saved = stringResource(R.string.msg_backup_saved),
    writeError = stringResource(R.string.error_backup_write),
    watchAway = stringResource(R.string.error_watch_not_connected),
    show = stringResource(R.string.button_show),
)

/**
 * Settings › Backup and restore (SPEC §4.12.4, the family's page from News): what a backup holds, Create backup and
 * Restore from backup. The app's own choices; a watch's settings are backed up in that watch's settings
 * ([WatchBackupScreen]).
 */
@Composable
fun BackupScreen(onBack: () -> Unit, snackbars: SnackbarHostState, messageScope: CoroutineScope) {
    val context = LocalContext.current
    val app = context.applicationContext as SecondOSApplication
    val lastBackup by app.backup.lastBackup.collectAsState()
    var saving by remember { mutableStateOf(false) }
    var errorShown by rememberSaveable(stateSaver = ErrorDetails.saver) { mutableStateOf(null) }
    val texts = saveTexts()
    val restore = rememberRestoreAction(snackbars, messageScope)

    val create = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("application/json")) { uri: Uri? ->
        uri?.let { messageScope.launchSave(it, snackbars, texts, { on -> saving = on }, { error -> errorShown = error }, app.backup::create) }
    }

    SettingsPage(title = stringResource(R.string.title_backup), onBack = onBack) {
        SettingsDescription(stringResource(R.string.msg_backup_intro))
        SettingsGroup {
            row { shapes ->
                CreateBackupRow(shapes, stringResource(R.string.label_create_backup), saving, lastBackup?.let { stringResource(R.string.label_last_backup, backupDate(context, it)) } ?: stringResource(R.string.label_no_backup)) {
                    create.launch(backupFileName())
                }
            }
            row { shapes ->
                SegmentedListItem(
                    onClick = restore.pick,
                    shapes = shapes,
                    colors = settingsRowColors(),
                    leadingContent = { RowIcon(R.drawable.ic_settings_backup_restore) },
                    supportingContent = { Text(stringResource(R.string.desc_restore_backup)) },
                ) {
                    Text(stringResource(R.string.label_restore_backup))
                }
            }
        }
    }
    errorShown?.let { ErrorDetailsDialog(it) { errorShown = null } }
}

/**
 * The watch's settings › Backup and restore (LOGIKA-5, D84–D86; owner, 19 Dec 2026: a watch's backup is that
 * watch's, in its settings – an app may come to keep several watches): the same two rows as the app's page, for the
 * settings of the watch. Made from the connected watch and restored to it: without it both rows are disabled.
 */
@Composable
fun WatchBackupScreen(onBack: () -> Unit, snackbars: SnackbarHostState, messageScope: CoroutineScope) {
    val context = LocalContext.current
    val app = context.applicationContext as SecondOSApplication
    val lastBackup by app.backup.lastWatchBackup.collectAsState()
    val link by app.link.state.collectAsState()
    val connected = link == LinkState.Connected
    val restoring by app.backup.restoringWatch.collectAsState()
    var saving by remember { mutableStateOf(false) }
    var errorShown by rememberSaveable(stateSaver = ErrorDetails.saver) { mutableStateOf(null) }
    val texts = saveTexts()
    val restore = rememberRestoreAction(snackbars, messageScope, watch = true)

    val create = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("application/json")) { uri: Uri? ->
        uri?.let { messageScope.launchSave(it, snackbars, texts, { on -> saving = on }, { error -> errorShown = error }, app.backup::createWatch) }
    }

    SettingsPage(title = stringResource(R.string.title_backup), onBack = onBack, pinned = if (connected) null else { { NotConnectedLine() } }) {
        SettingsDescription(stringResource(R.string.msg_watch_backup_intro))
        SettingsGroup {
            row { shapes ->
                val supporting = lastBackup?.let { stringResource(R.string.label_last_backup, backupDate(context, it)) } ?: stringResource(R.string.label_no_backup)
                CreateBackupRow(shapes, stringResource(R.string.label_create_backup), saving, supporting, enabled = connected && !restoring) {
                    // Asked first: a file the picker makes for a watch that has gone, or hasn't spoken yet, would be left empty (the family's, from Keyboard)
                    messageScope.launch {
                        if (!app.backup.watchReady()) {
                            messageScope.reportFailure(snackbars, texts.watchAway, "Not connected, or no options heard from the watch", texts.show) { errorShown = it }
                            return@launch
                        }
                        try {
                            create.launch(WatchBackup.fileName(app.link.record.value?.watchId, backupStamp()))
                        } catch (_: IllegalStateException) {
                            // The page went while the watch was asked: its picker is no longer there to open
                        }
                    }
                }
            }
            row { shapes ->
                val restoringText = stringResource(R.string.label_restoring_watch)
                SegmentedListItem(
                    onClick = restore.pick,
                    enabled = connected && !restoring,
                    shapes = shapes,
                    colors = settingsRowColors(),
                    leadingContent = {
                        if (restoring) Box(Modifier.size(40.dp), contentAlignment = Alignment.Center) { LoadingIndicator(Modifier.size(40.dp)) }
                        else RowIcon(R.drawable.ic_settings_backup_restore)
                    },
                    supportingContent = { Text(if (restoring) restoringText else stringResource(R.string.desc_restore_watch_backup)) },
                    modifier = Modifier.semantics { if (restoring) stateDescription = restoringText },
                ) {
                    Text(stringResource(R.string.label_restore_backup))
                }
            }
        }
    }
    errorShown?.let { ErrorDetailsDialog(it) { errorShown = null } }
}

@Composable
private fun CreateBackupRow(shapes: ListItemShapes, title: String, saving: Boolean, supporting: String, enabled: Boolean = true, onClick: () -> Unit) {
    val savingText = stringResource(R.string.label_saving_backup)
    SegmentedListItem(
        onClick = onClick,
        enabled = enabled && !saving,
        shapes = shapes,
        colors = settingsRowColors(),
        leadingContent = {
            if (saving) Box(Modifier.size(40.dp), contentAlignment = Alignment.Center) { LoadingIndicator(Modifier.size(40.dp)) }
            else RowIcon(R.drawable.ic_save)
        },
        supportingContent = { Text(if (saving) savingText else supporting) },
        modifier = Modifier.semantics { if (saving) stateDescription = savingText },
    ) {
        Text(title)
    }
}
