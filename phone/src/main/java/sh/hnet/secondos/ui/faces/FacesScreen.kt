@file:OptIn(ExperimentalMaterial3ExpressiveApi::class, ExperimentalMaterial3Api::class)

package sh.hnet.secondos.ui.faces

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.asPaddingValues
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.GridItemSpan
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.ExperimentalMaterial3ExpressiveApi
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.Icon
import androidx.compose.material3.LoadingIndicator
import androidx.compose.material3.LocalContentColor
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.SegmentedListItem
import androidx.compose.material3.SheetValue
import androidx.compose.material3.SnackbarDuration
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.SnackbarResult
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.material3.rememberBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import sh.hnet.secondos.R
import sh.hnet.secondos.SecondOSApplication
import sh.hnet.secondos.link.FaceChoice
import sh.hnet.secondos.link.LinkState
import sh.hnet.secondos.link.WatchFaces
import sh.hnet.secondos.link.choice
import sh.hnet.secondos.protocol.wire.FacePhase
import sh.hnet.secondos.protocol.wire.WatchFace
import sh.hnet.secondos.ui.components.EmptyState
import sh.hnet.secondos.ui.components.SettingsGroupHeader
import sh.hnet.secondos.ui.components.TooltipIconButton
import sh.hnet.secondos.ui.components.groupShapes
import sh.hnet.secondos.ui.components.launchSnackbar
import sh.hnet.secondos.ui.components.settingsRowColors
import sh.hnet.secondos.ui.watch.NotConnectedLine

/** How long a choice of the current face waits for the watch's word before the page stops showing it as being set. */
private const val CHOICE_MS = 15_000L

/** A choice of the current face on its way: which face, and its number among the session's choices (the watch says when it is answered). */
private data class Choosing(val id: String, val request: Int)

/**
 * The watch's faces (faces SPEC §5, boards F02–F04): the face on the watch on top, then every face installed, in
 * the watch's order, split by what the watch's own picker shows. A tap opens the face's sheet: making it the current
 * one, showing or hiding it. Everything happens on the watch – the page shows what the watch reports.
 */
@Composable
fun FacesScreen(onBack: () -> Unit, onEdit: (String) -> Unit, snackbars: SnackbarHostState, messageScope: CoroutineScope) {
    val app = LocalContext.current.applicationContext as SecondOSApplication
    val link = app.link
    val state by link.state.collectAsState()
    val faces by link.faces.collectAsState()
    val spoken by link.facesSpoken.collectAsState()
    val edited by link.facesEdited.collectAsState()
    val connected = state == LinkState.Connected

    var choosing by remember { mutableStateOf<Choosing?>(null) }
    var sheetId by rememberSaveable { mutableStateOf<String?>(null) }
    // The sheet leaves by itself: the choice made on it ended, or its face was hidden
    var closing by remember(sheetId) { mutableStateOf(false) }

    // A watch that doesn't speak of its faces has no such page (its row is gone from the watch's page too)
    LaunchedEffect(spoken) { if (spoken == false) onBack() }

    // The choice ends with the watch's word: the face runs or doesn't (the sheet closes, the page shows which), or
    // the watch didn't take the choice; without a word it is given up
    val known = faces
    val end = choosing?.let { known?.choice(it.id, it.request) }
    LaunchedEffect(choosing, end) {
        val made = choosing ?: return@LaunchedEffect
        when (end) {
            FaceChoice.DONE, FaceChoice.FAILED -> {
                choosing = null
                if (sheetId == made.id) closing = true
            }
            FaceChoice.NOT_TAKEN -> choosing = null
            else -> {
                delay(CHOICE_MS)
                choosing = null
            }
        }
    }
    // Without the watch nothing is being set
    LaunchedEffect(connected) { if (!connected) choosing = null }

    val scrollBehavior = TopAppBarDefaults.pinnedScrollBehavior()
    Column(Modifier.fillMaxSize()) {
        TopAppBar(
            title = { Text(stringResource(R.string.title_faces), maxLines = 1, modifier = Modifier.semantics { heading() }) },
            navigationIcon = { TooltipIconButton(R.drawable.ic_arrow_back, stringResource(R.string.content_description_back), onBack) },
            scrollBehavior = scrollBehavior,
        )
        if (!connected) NotConnectedLine()
        if (known == null) {
            // Nothing heard from the watch in this run of the app: away, there is nothing to show; connected, its
            // word is on its way (a watch not unlocked since it started says nothing until it is)
            if (connected) {
                Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) { LoadingIndicator(Modifier.size(48.dp)) }
            } else {
                EmptyState(R.drawable.ic_watch_off, stringResource(R.string.desc_no_faces))
            }
            return@Column
        }
        val current = known.state.faces.firstOrNull { it.id == known.state.current }
        // What the watch said of its current face counts while it is the watch's word now: a face it was starting
        // when the link went is not being started on this page (review)
        val live = connected && known.fresh
        val (visible, hidden) = known.state.faces.partition { it.visible || it.id == current?.id }
        fun setting(face: WatchFace) = choosing?.id == face.id || (live && face.id == current?.id && known.state.facePhase == FacePhase.STARTING)
        fun failed(face: WatchFace) = face.failed || (face.id == current?.id && known.state.facePhase == FacePhase.FAILED)
        LazyVerticalGrid(
            columns = GridCells.Fixed(3),
            modifier = Modifier.fillMaxSize().nestedScroll(scrollBehavior.nestedScrollConnection),
            contentPadding = PaddingValues(start = 16.dp, end = 16.dp, top = 8.dp, bottom = 24.dp + WindowInsets.navigationBars.asPaddingValues().calculateBottomPadding()),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            // The page's own items and the faces don't share names: a face's id is whatever the watch sent (review)
            if (current != null) {
                item(key = "page current", span = { GridItemSpan(maxLineSpan) }, contentType = "current") {
                    CurrentFace(
                        // Editing is offered for a watch that takes it from the phone
                        if (edited) current else current.copy(editable = false),
                        setting = setting(current),
                        failed = failed(current),
                        connected = connected,
                        modifier = Modifier.animateItem(),
                        onClick = { sheetId = current.id },
                        onEdit = { onEdit(current.id) },
                    )
                }
            }
            item(key = "page visible", span = { GridItemSpan(maxLineSpan) }, contentType = "header") {
                Box(Modifier.animateItem()) { SettingsGroupHeader(stringResource(R.string.header_faces_visible)) }
            }
            items(visible, key = { "face ${it.id}" }, contentType = { "face" }) { face ->
                FaceTile(face, current = face.id == current?.id, hidden = false, setting = setting(face), failed = failed(face), modifier = Modifier.animateItem(), onClick = { sheetId = face.id })
            }
            if (hidden.isNotEmpty()) {
                item(key = "page hidden", span = { GridItemSpan(maxLineSpan) }, contentType = "header") {
                    Box(Modifier.animateItem()) { SettingsGroupHeader(stringResource(R.string.header_faces_hidden)) }
                }
                items(hidden, key = { "face ${it.id}" }, contentType = { "face" }) { face ->
                    FaceTile(face, current = false, hidden = true, setting = setting(face), failed = failed(face), modifier = Modifier.animateItem(), onClick = { sheetId = face.id })
                }
            }
        }
    }

    val open = sheetId
    val face = open?.let { id -> known?.state?.faces?.firstOrNull { it.id == id } }
    // The face left the watch while its sheet was open: the sheet closes and the page says which face it was. Not
    // when the faces themselves are gone (the watch forgotten): that is no face removed
    val removed = stringResource(R.string.msg_face_removed)
    val openName = remember { mutableStateOf<String?>(null) }
    SideEffect { if (face != null) openName.value = face.name }
    LaunchedEffect(open, face == null) {
        if (open != null && face == null) {
            sheetId = null
            if (known != null) openName.value?.let { name -> messageScope.launchSnackbar(snackbars, removed.format(name)) }
        }
        if (open == null) openName.value = null
    }
    if (known == null || face == null) return

    val isCurrent = face.id == known.state.current
    val isSetting = choosing?.id == face.id || (connected && known.fresh && isCurrent && known.state.facePhase == FacePhase.STARTING)
    val hiddenText = stringResource(R.string.msg_face_hidden)
    val undo = stringResource(R.string.button_undo)
    // Each face's sheet is its own, with its own state: one that left without its closing motion leaves nothing behind (review)
    key(open) {
        // Whole or not at all, as the family's sheets that hold a few things
        val sheetState = rememberBottomSheetState(initialValue = SheetValue.Hidden, enabledValues = setOf(SheetValue.Hidden, SheetValue.Expanded))
        LaunchedEffect(closing) {
            if (closing) {
                sheetState.hide()
                sheetId = null
            }
        }
        ModalBottomSheet(onDismissRequest = { sheetId = null }, sheetState = sheetState, containerColor = MaterialTheme.colorScheme.surfaceContainerLow) {
            FaceSheet(
                face = if (edited) face else face.copy(editable = false),
                faces = known,
                current = isCurrent,
                setting = isSetting,
                failed = face.failed || (isCurrent && known.state.facePhase == FacePhase.FAILED),
                connected = connected,
                onSet = { link.setFace(face.id)?.let { choosing = Choosing(face.id, it) } },
                onEdit = {
                    sheetId = null
                    onEdit(face.id)
                },
                // One step for both (SPEC §6.7): the face is chosen and its editor opens at once, waiting for it to run
                onSetAndEdit = {
                    if (link.setFace(face.id) != null) {
                        sheetId = null
                        onEdit(face.id)
                    }
                },
                onVisible = { shown ->
                    val request = link.setFaceVisible(face.id, shown)
                    if (shown) {
                        // Shown again: nothing to take back any more
                        snackbars.currentSnackbarData?.dismiss()
                    } else if (request != null) {
                        // The face leaves the place the user was looking at: hiding can be taken back (SPEC §5.4). The
                        // sheet is a window of its own, over the page's messages: it closes first (review)
                        closing = true
                        messageScope.launch {
                            snackbars.currentSnackbarData?.dismiss()
                            if (snackbars.showSnackbar(hiddenText.format(face.name), actionLabel = undo, duration = SnackbarDuration.Short) == SnackbarResult.ActionPerformed) {
                                link.setFaceVisible(face.id, true)
                            }
                        }
                    }
                    request
                },
            )
        }
    }
}

/** The face on the watch, on top of the page: its picture large, its name, how it fares. */
@Composable
private fun CurrentFace(face: WatchFace, setting: Boolean, failed: Boolean, connected: Boolean, modifier: Modifier, onClick: () -> Unit, onEdit: () -> Unit) {
    Column(modifier.fillMaxWidth().padding(bottom = 20.dp), horizontalAlignment = Alignment.CenterHorizontally) {
        val description = faceDescription(face, current = true, hidden = false, setting = setting, failed = failed)
        key(face.id) {
            FacePicture(face.pictureHash, 140.dp, badge = badge(current = false, setting = setting, failed = failed), onClick = onClick, description = description)
        }
        Spacer(Modifier.height(12.dp))
        Text(face.name, style = MaterialTheme.typography.titleLarge, textAlign = TextAlign.Center, maxLines = 2, overflow = TextOverflow.Ellipsis)
        Spacer(Modifier.height(4.dp))
        StateLine(current = true, setting = setting, failed = failed, system = false, large = true)
        // A face with nothing to edit has no button, and no word about why (SPEC §5.3)
        if (face.editable && !failed && !setting) {
            Spacer(Modifier.height(12.dp))
            FilledTonalButton(onClick = onEdit, enabled = connected, modifier = Modifier.height(40.dp)) {
                Icon(painterResource(R.drawable.ic_edit), contentDescription = null, modifier = Modifier.size(ButtonDefaults.IconSize))
                Spacer(Modifier.width(ButtonDefaults.IconSpacing))
                Text(stringResource(R.string.button_edit))
            }
        }
    }
}

/** A face among the others: its picture, its name, how it fares – one thing to tap. */
@Composable
private fun FaceTile(face: WatchFace, current: Boolean, hidden: Boolean, setting: Boolean, failed: Boolean, modifier: Modifier, onClick: () -> Unit) {
    val description = faceDescription(face, current, hidden, setting, failed)
    // With the room above the picture for the ring, the rows are 16 dp apart
    Box(modifier.padding(bottom = 10.dp)) {
        // What is tapped lies under the face, in the tile's shape: the current face's ring reaches past the tile's
        // edge and mustn't be cut by it
        Box(
            Modifier
                .matchParentSize()
                .clip(MaterialTheme.shapes.large)
                .clickable(role = Role.Button, onClick = onClick)
                .semantics { contentDescription = description },
        )
        Column(Modifier.fillMaxWidth().padding(top = 6.dp).clearAndSetSemantics { }, horizontalAlignment = Alignment.CenterHorizontally) {
            FacePicture(face.pictureHash, 96.dp, ring = current && !failed && !setting, badge = badge(current, setting, failed))
            Spacer(Modifier.height(8.dp))
            Text(face.name, style = MaterialTheme.typography.titleSmall, textAlign = TextAlign.Center, maxLines = 2, overflow = TextOverflow.Ellipsis)
            StateLine(current, setting, failed, system = false, large = false)
        }
    }
}

private fun badge(current: Boolean, setting: Boolean, failed: Boolean) = when {
    setting -> FaceBadge.BUSY
    failed -> FaceBadge.FAILED
    current -> FaceBadge.CURRENT
    else -> FaceBadge.NONE
}

/** "Modern, Bieżąca", "UltraBlack, Ukryta", "Pilot, Nie działa": a face as one thing to a screen reader (SPEC §11). */
@Composable
private fun faceDescription(face: WatchFace, current: Boolean, hidden: Boolean, setting: Boolean, failed: Boolean): String {
    val word = when {
        setting -> stringResource(R.string.label_face_setting)
        failed -> stringResource(R.string.label_face_not_working)
        current -> stringResource(R.string.label_current_face)
        hidden -> stringResource(R.string.label_face_hidden)
        else -> null
    }
    return listOfNotNull(face.name, word).joinToString(", ")
}

/** How a face fares, under its name: being set, not working, the current one, the system's own; nothing otherwise. */
@Composable
private fun StateLine(current: Boolean, setting: Boolean, failed: Boolean, system: Boolean, large: Boolean) {
    val style = if (large) MaterialTheme.typography.bodyMedium else MaterialTheme.typography.bodySmall
    when {
        setting -> Text(stringResource(R.string.label_face_setting), style = style, color = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite })
        failed -> Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite }) {
            if (large) {
                Icon(painterResource(R.drawable.ic_error), contentDescription = null, tint = MaterialTheme.colorScheme.error, modifier = Modifier.size(18.dp))
                Spacer(Modifier.width(4.dp))
            }
            Text(stringResource(R.string.label_face_not_working), style = style, color = MaterialTheme.colorScheme.error)
        }
        current -> Text(stringResource(R.string.label_current_face), style = style, color = MaterialTheme.colorScheme.onSurfaceVariant)
        system -> Text(stringResource(R.string.label_system_face), style = style, color = MaterialTheme.colorScheme.onSurfaceVariant)
    }
}

/**
 * Everything about one face (SPEC §5.3): its picture large, making it the current one – the button shows the work
 * while the watch switches –, and whether the watch's own picker shows it. The current face is always shown.
 *
 * @param onVisible Shows or hides the face; the choice's number among the session's, or null when it couldn't be made
 */
@Composable
private fun FaceSheet(
    face: WatchFace,
    faces: WatchFaces,
    current: Boolean,
    setting: Boolean,
    failed: Boolean,
    connected: Boolean,
    onSet: () -> Unit,
    onEdit: () -> Unit,
    onSetAndEdit: () -> Unit,
    onVisible: (Boolean) -> Int?,
) {
    Column(
        // A long name at a large font takes the room: the switch stays within reach
        Modifier.fillMaxWidth().verticalScroll(rememberScrollState()).padding(horizontal = 16.dp).padding(bottom = 16.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        key(face.id) {
            FacePicture(face.pictureHash, 140.dp, badge = if (failed && !setting) FaceBadge.FAILED else FaceBadge.NONE, outline = MaterialTheme.colorScheme.surfaceContainerLow)
        }
        Spacer(Modifier.height(12.dp))
        Text(face.name, style = MaterialTheme.typography.titleLarge, textAlign = TextAlign.Center)
        Spacer(Modifier.height(4.dp))
        // While the face is being set the button says so, and the line says nothing of how it fared before
        StateLine(current = current && !setting, setting = false, failed = failed && !setting, system = face.system, large = true)
        // The current face that runs has nothing to set; one that doesn't work can be tried again, as on the watch
        if (!current || failed || setting) {
            Spacer(Modifier.height(16.dp))
            Button(onClick = onSet, enabled = connected && !setting, modifier = Modifier.fillMaxWidth().height(56.dp)) {
                if (setting) {
                    LoadingIndicator(color = LocalContentColor.current, modifier = Modifier.size(24.dp))
                    Spacer(Modifier.width(8.dp))
                    Text(stringResource(R.string.label_face_setting))
                } else {
                    Text(stringResource(R.string.button_set_face))
                }
            }
            // A face that can be edited: chosen and edited in one step (it is edited only while it is on the watch)
            if (face.editable && !failed && !setting) {
                Spacer(Modifier.height(8.dp))
                OutlinedButton(onClick = onSetAndEdit, enabled = connected, modifier = Modifier.fillMaxWidth().height(56.dp)) { Text(stringResource(R.string.button_set_and_edit)) }
            }
        } else if (face.editable) {
            Spacer(Modifier.height(16.dp))
            Button(onClick = onEdit, enabled = connected, modifier = Modifier.fillMaxWidth().height(56.dp)) { Text(stringResource(R.string.button_edit)) }
        }
        Spacer(Modifier.height(16.dp))
        // The current face, and one being made it, is always shown. Otherwise the switch keeps the user's word until
        // the watch has answered that choice, then shows the watch's (a change not taken goes back); with the watch
        // gone, the watch's last word
        val always = current || setting
        var asked by remember(face.id, connected) { mutableStateOf<Pair<Int, Boolean>?>(null) }
        val shown = always || (asked?.takeIf { faces.fresh && faces.state.answered < it.first }?.second ?: face.visible)
        SegmentedListItem(
            checked = shown,
            onCheckedChange = { wanted -> asked = onVisible(wanted)?.let { it to wanted } },
            enabled = connected && !always,
            shapes = groupShapes(0, 1),
            colors = settingsRowColors(),
            trailingContent = { Switch(checked = shown, onCheckedChange = null, enabled = connected && !always) },
            supportingContent = { Text(stringResource(if (current) R.string.desc_face_always_visible else R.string.desc_face_visible)) },
        ) {
            Text(stringResource(R.string.label_face_visible))
        }
    }
}
