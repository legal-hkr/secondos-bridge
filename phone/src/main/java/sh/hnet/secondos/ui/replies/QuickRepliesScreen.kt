@file:OptIn(ExperimentalMaterial3ExpressiveApi::class)

package sh.hnet.secondos.ui.replies

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.material3.ExperimentalMaterial3ExpressiveApi
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.SegmentedListItem
import androidx.compose.material3.SnackbarDuration
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.SnackbarResult
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.customActions
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch
import sh.hnet.secondos.R
import sh.hnet.secondos.SecondOSApplication
import sh.hnet.secondos.notifications.QuickReplyRules
import sh.hnet.secondos.ui.components.ConfirmDestructiveDialog
import sh.hnet.secondos.ui.components.DestructiveButton
import sh.hnet.secondos.ui.components.EmptyState
import sh.hnet.secondos.ui.components.LazySettingsPage
import sh.hnet.secondos.ui.components.MAIN_ACTION_CLEARANCE
import sh.hnet.secondos.ui.components.MainActionButton
import sh.hnet.secondos.ui.components.NameDialog
import sh.hnet.secondos.ui.components.SETTINGS_GROUP_GAP
import sh.hnet.secondos.ui.components.SETTINGS_ROW_GAP
import sh.hnet.secondos.ui.components.TooltipIconButton
import sh.hnet.secondos.ui.components.dragHandle
import sh.hnet.secondos.ui.components.groupShapes
import sh.hnet.secondos.ui.components.mainActionPlace
import sh.hnet.secondos.ui.components.moveActions
import sh.hnet.secondos.ui.components.rememberReorderState
import sh.hnet.secondos.ui.components.reorderableItem
import sh.hnet.secondos.ui.components.settingsRowColors

/**
 * Quick replies (SPEC §4.10, board 10): the ready replies the watch offers, in the user's order. A row is dragged by
 * its handle, opens its text for editing and has its own Delete, which acts at once with Undo in the snackbar (the
 * family's way, as Keyboard's languages); "Dodaj odpowiedź" is the page's main action, "Przywróć domyślne" asks first.
 * Every change is stored at once and the relay sends the new list to the watch.
 *
 * @param messageScope The shell's scope: an Undo outlives the page
 */
@Composable
fun QuickRepliesScreen(onBack: () -> Unit, snackbars: SnackbarHostState, messageScope: CoroutineScope) {
    val app = LocalContext.current.applicationContext as SecondOSApplication
    val store = app.replies
    val stored by store.state.collectAsState()
    val haptics = LocalHapticFeedback.current
    val list = rememberLazyListState()
    val deleted = stringResource(R.string.msg_reply_deleted)
    val undo = stringResource(R.string.button_undo)

    // Local order while dragging; the stored order leads otherwise (as Keyboard's languages)
    val rows = remember { mutableStateListOf<String>().apply { addAll(stored.orEmpty()) } }
    // A dropped order waiting for its write: the stored order isn't put back meanwhile
    var pending by remember { mutableStateOf<List<String>?>(null) }
    val reorder = rememberReorderState(
        listState = list,
        canMove = { key -> key in rows },
        onStart = { haptics.performHapticFeedback(HapticFeedbackType.LongPress) },
        onMove = { from, to ->
            val a = rows.indexOf(from)
            val b = rows.indexOf(to)
            if (a >= 0 && b >= 0) rows.add(b, rows.removeAt(a))
        },
        onDrop = { _ ->
            val order = rows.toList()
            pending = order
            messageScope.launch {
                // What is stored may have changed since the drag began (a row deleted meanwhile): the list waits for
                // what was really written, or it would never follow the store again (review)
                var written = order
                store.update { current -> (order.filter { it in current } + current.filter { it !in order }).also { written = it } }
                if (pending === order) pending = written
            }
        },
    )
    LaunchedEffect(stored, reorder.draggedKey, pending) {
        val now = stored ?: return@LaunchedEffect
        if (reorder.draggedKey != null) return@LaunchedEffect
        pending?.let { order ->
            if (order != now) return@LaunchedEffect
            pending = null
        }
        if (rows.toList() != now) {
            rows.clear()
            rows.addAll(now)
        }
    }

    /** At once, with Undo: back at its place when Undo is tapped. */
    fun delete(reply: String) {
        messageScope.launch {
            var position = -1
            store.update { current ->
                position = current.indexOf(reply)
                current - reply
            }
            if (position < 0) return@launch
            snackbars.currentSnackbarData?.dismiss()
            if (snackbars.showSnackbar(deleted.format(reply), actionLabel = undo, duration = SnackbarDuration.Short) == SnackbarResult.ActionPerformed) {
                store.update { current -> if (QuickReplyRules.duplicate(current, reply)) current else current.toMutableList().apply { add(position.coerceAtMost(size), reply) } }
            }
        }
    }

    var adding by rememberSaveable { mutableStateOf(false) }
    var editing by rememberSaveable { mutableStateOf<String?>(null) }
    var resetting by rememberSaveable { mutableStateOf(false) }

    Box(Modifier.fillMaxSize()) {
        LazySettingsPage(title = stringResource(R.string.title_quick_replies), onBack = onBack, state = list) {
            if (stored?.isEmpty() == true) {
                item(key = KEY_EMPTY) { EmptyState(R.drawable.ic_quickreply, stringResource(R.string.label_no_replies), Modifier.padding(top = 48.dp)) }
            }
            itemsIndexed(rows, key = { _, reply -> reply }) { position, reply ->
                val dragged = reorder.draggedKey == reply
                val shapes = groupShapes(position, rows.size)
                val moves = moveActions(position, rows.size) { to ->
                    messageScope.launch { store.update { current -> current.toMutableList().apply { val from = indexOf(reply); if (from >= 0) add(to.coerceIn(0, size - 1), removeAt(from)) } } }
                }
                Box(
                    Modifier
                        .then(if (dragged) Modifier else Modifier.animateItem())
                        .padding(bottom = if (position < rows.lastIndex) SETTINGS_ROW_GAP else 0.dp)
                        .reorderableItem(reorder, reply, liftedShape = shapes.shape, liftedElevation = 1.dp)
                        .semantics { customActions = moves },
                ) {
                    SegmentedListItem(
                        // The press that ends a drag is not a tap
                        onClick = { if (reorder.draggedKey == null) editing = reply },
                        shapes = shapes,
                        colors = settingsRowColors(),
                        leadingContent = {
                            Box(Modifier.size(48.dp).dragHandle(reorder, reply), contentAlignment = Alignment.Center) {
                                Icon(painterResource(R.drawable.ic_drag_indicator), contentDescription = null, tint = MaterialTheme.colorScheme.onSurfaceVariant)
                            }
                        },
                        trailingContent = { TooltipIconButton(R.drawable.ic_delete, stringResource(R.string.content_description_delete), { delete(reply) }) },
                    ) {
                        Text(reply, maxLines = 2, overflow = TextOverflow.Ellipsis)
                    }
                }
            }
            if (stored != null) {
                item(key = KEY_DEFAULTS) {
                    DestructiveButton(stringResource(R.string.label_restore_defaults), R.drawable.ic_restart_alt, { resetting = true }, Modifier.padding(top = SETTINGS_GROUP_GAP))
                }
            }
            item(key = KEY_CLEARANCE) { Spacer(Modifier.height(MAIN_ACTION_CLEARANCE)) }
        }
        // Up to as many as the watch takes
        if (rows.size < QuickReplyRules.MAX_COUNT) {
            MainActionButton(R.drawable.ic_add, stringResource(R.string.button_add_reply), onClick = { adding = true }, modifier = Modifier.align(Alignment.BottomCenter).mainActionPlace())
        }
    }

    val duplicate = stringResource(R.string.error_reply_duplicate)
    if (adding) {
        NameDialog(
            title = stringResource(R.string.dialog_add_reply_title),
            fieldLabel = stringResource(R.string.label_reply),
            initial = "",
            onDismiss = { adding = false },
            problem = { text -> if (QuickReplyRules.duplicate(stored.orEmpty(), text)) duplicate else null },
            maxLength = QuickReplyRules.MAX_LENGTH,
            counter = true,
        ) { text ->
            adding = false
            messageScope.launch { store.update { current -> if (QuickReplyRules.duplicate(current, text)) current else current + QuickReplyRules.clean(text) } }
        }
    }
    editing?.let { old ->
        val index = stored.orEmpty().indexOf(old)
        NameDialog(
            title = stringResource(R.string.dialog_edit_reply_title),
            fieldLabel = stringResource(R.string.label_reply),
            initial = old,
            onDismiss = { editing = null },
            problem = { text -> if (QuickReplyRules.duplicate(stored.orEmpty(), text, except = index)) duplicate else null },
            maxLength = QuickReplyRules.MAX_LENGTH,
            counter = true,
        ) { text ->
            editing = null
            messageScope.launch {
                store.update { current ->
                    val at = current.indexOf(old)
                    if (at < 0 || QuickReplyRules.duplicate(current, text, except = at)) current else current.toMutableList().apply { set(at, QuickReplyRules.clean(text)) }
                }
            }
        }
    }
    if (resetting) {
        ConfirmDestructiveDialog(
            icon = R.drawable.ic_restart_alt,
            title = stringResource(R.string.dialog_reset_replies_title),
            text = AnnotatedString(stringResource(R.string.dialog_reset_replies_text)),
            confirmLabel = stringResource(R.string.button_restore),
            onConfirm = {
                resetting = false
                messageScope.launch { store.reset() }
            },
            onDismiss = { resetting = false },
        )
    }
}

// The list's other rows: numbers, so no reply's text – a row's key – can be one of them (review)
private const val KEY_EMPTY = 0
private const val KEY_DEFAULTS = 1
private const val KEY_CLEARANCE = 2
