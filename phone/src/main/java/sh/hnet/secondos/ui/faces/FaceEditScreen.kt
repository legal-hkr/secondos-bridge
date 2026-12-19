@file:OptIn(ExperimentalMaterial3ExpressiveApi::class, ExperimentalMaterial3Api::class)

package sh.hnet.secondos.ui.faces

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.expandVertically
import androidx.compose.animation.shrinkVertically
import androidx.compose.foundation.Image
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
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.material3.ButtonGroupDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.ExperimentalMaterial3ExpressiveApi
import androidx.compose.material3.Icon
import androidx.compose.material3.ListItemShapes
import androidx.compose.material3.LoadingIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.SegmentedListItem
import androidx.compose.material3.SnackbarDuration
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.SnackbarResult
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.ToggleButton
import androidx.compose.material3.ToggleButtonDefaults
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import sh.hnet.secondos.R
import sh.hnet.secondos.SecondOSApplication
import sh.hnet.secondos.link.LinkState
import sh.hnet.secondos.link.checked
import sh.hnet.secondos.link.shown
import sh.hnet.secondos.link.styleKey
import sh.hnet.secondos.protocol.wire.FacePhase
import sh.hnet.secondos.protocol.wire.FaceSchema
import sh.hnet.secondos.protocol.wire.StyleKind
import sh.hnet.secondos.protocol.wire.StyleOption
import sh.hnet.secondos.protocol.wire.StyleSetting
import sh.hnet.secondos.protocol.wire.StyleValue
import sh.hnet.secondos.ui.components.EmptyState
import sh.hnet.secondos.ui.components.SETTINGS_ROW_GAP
import sh.hnet.secondos.ui.components.SettingsSliderRow
import sh.hnet.secondos.ui.components.TooltipIconButton
import sh.hnet.secondos.ui.components.groupShapes
import sh.hnet.secondos.ui.components.launchSnackbar
import sh.hnet.secondos.ui.components.settingsRowColors
import sh.hnet.secondos.ui.watch.NotConnectedLine
import sh.hnet.secondos.ui.watch.watchBlob
import java.text.NumberFormat

/** How long a face chosen to be edited may take to become the one on the watch before the page says it didn't. */
private const val SET_MS = 15_000L

/** After a change the old picture stays; without a new one for this long, the picture shows that one is coming – and stops waiting for it after [PICTURE_MS]. */
private const val BUSY_AFTER_MS = 300L
private const val PICTURE_MS = 4000L

/** How many pictures of options not applied are asked of the watch at a time (faces SPEC §6.3), and how often one the watch didn't draw is asked for. */
private const val PREVIEWS_AT_ONCE = 12
private const val PREVIEW_TRIES = 2

/** Up to three options with names this short stand in the row itself, as connected buttons (the family's rule for a few choices). */
private const val SHORT_NAME = 10

/**
 * Editing the face on the watch (faces SPEC §6, boards F05–F07): the face large and pinned, its settings under it –
 * whatever the face gives, in its own words –, every change on the wrist at once. A face is edited only while it is
 * the one on the watch: opened for another face that was just chosen, the page waits for it to run.
 */
@Composable
fun FaceEditScreen(faceId: String, onBack: () -> Unit, snackbars: SnackbarHostState, messageScope: CoroutineScope) {
    val app = LocalContext.current.applicationContext as SecondOSApplication
    val link = app.link
    val state by link.state.collectAsState()
    val faces by link.faces.collectAsState()
    val followed by link.faceStyle.collectAsState()
    val spoken by link.facesSpoken.collectAsState()
    val previews by link.facePreviews.collectAsState()
    val connected = state == LinkState.Connected
    val known = faces
    val face = known?.state?.faces?.firstOrNull { it.id == faceId }
    val live = connected && known?.fresh == true
    val isCurrent = known?.state?.current == faceId
    val phase = known?.state?.facePhase
    val ready = live && isCurrent && phase == FacePhase.RUNNING

    // A watch that doesn't speak of its faces has no such page; a face that left the watch closes its own, named
    LaunchedEffect(spoken) { if (spoken == false) onBack() }
    val removed = stringResource(R.string.msg_face_removed)
    val name = remember { mutableStateOf<String?>(null) }
    SideEffect { if (face != null) name.value = face.name }
    LaunchedEffect(known != null, face == null) {
        if (known != null && face == null) {
            name.value?.let { messageScope.launchSnackbar(snackbars, removed.format(it)) }
            onBack()
        }
    }

    // Opened for a face just chosen: it is waited for. A face that was edited here and is no longer the one on the
    // watch – another was chosen there – has nothing to edit: the page leaves
    var waited by remember { mutableStateOf(false) }
    var wasReady by remember { mutableStateOf(false) }
    LaunchedEffect(ready) { if (ready) wasReady = true }
    LaunchedEffect(live, isCurrent) {
        waited = false
        if (live && !isCurrent) {
            if (wasReady) {
                onBack()
            } else {
                delay(SET_MS)
                waited = true
            }
        }
    }
    val setting = live && ((isCurrent && phase == FacePhase.STARTING) || (!isCurrent && !waited))
    val failed = live && ((isCurrent && phase == FacePhase.FAILED) || (!isCurrent && waited))

    // The face's settings: asked for once it runs, then followed; the settings themselves come as a blob. A face
    // that has said them and has none a person can change has nothing here: the page leaves
    LaunchedEffect(ready) { if (ready) link.followFaceStyle(faceId) }
    val style = followed?.takeIf { it.style.id == faceId && (it.fresh || !connected) }
    val schemaBytes = watchBlob(style?.style?.schemaHash)
    var schema by remember { mutableStateOf<FaceSchema?>(null) }
    LaunchedEffect(schemaBytes) {
        val known = schemaBytes?.let(FaceSchema::decode)?.checked() ?: return@LaunchedEffect
        if (known.settings.isEmpty()) onBack() else schema = known
    }

    // A value shows the user's word until the watch has answered that change, then the watch's: one it didn't take
    // goes back, and the page says so (SPEC §7)
    val watchValues = remember(style) { style?.style?.values.orEmpty().associateBy { it.setting } }
    val pending = remember { mutableStateMapOf<String, Pair<Int, StyleValue>>() }
    // How many of its own changes each setting has had answered: a slider goes back to the watch's value with each, and only then
    val resolved = remember { mutableStateMapOf<String, Int>() }
    val answered = style?.takeIf { it.fresh }?.style?.answered ?: 0
    val notTaken = stringResource(R.string.msg_face_change_not_taken)
    LaunchedEffect(answered, watchValues, connected) {
        if (!connected) {
            pending.clear()
            return@LaunchedEffect
        }
        val done = pending.filterValues { it.first <= answered }
        if (done.isEmpty()) return@LaunchedEffect
        val refused = done.any { (setting, asked) -> watchValues[setting] != asked.second }
        done.keys.forEach { key ->
            pending.remove(key)
            resolved[key] = (resolved[key] ?: 0) + 1
        }
        if (refused) messageScope.launchSnackbar(snackbars, notTaken)
    }
    val values = watchValues + pending.mapValues { it.value.second }

    // After a change the old picture stays; when no new one has come in a moment, the picture shows one is coming.
    // The picture is the face's with the watch's values again once a new one came after the last change was
    // answered – or none did, the look being the same
    var changes by remember { mutableIntStateOf(0) }
    var busy by remember { mutableStateOf(false) }
    var unsettled by remember { mutableStateOf(false) }
    val picture = rememberUpdatedState(face?.pictureHash)
    LaunchedEffect(changes) {
        if (changes == 0) return@LaunchedEffect
        val before = picture.value
        delay(BUSY_AFTER_MS)
        busy = true
        withTimeoutOrNull(PICTURE_MS) { snapshotFlow { picture.value != before && pending.isEmpty() }.first { it } }
        busy = false
        unsettled = false
    }
    val change = { value: StyleValue ->
        link.setFaceStyle(faceId, listOf(value))?.let { request ->
            pending[value.setting] = request to value
            unsettled = true
            changes++
        }
        Unit
    }

    // "Przywróć": the face as it was when the page opened, in one change; it can be taken back. What the page opened
    // with is the watch's answer to this visit's asking
    var initial by remember { mutableStateOf<Map<String, StyleValue>?>(null) }
    LaunchedEffect(style?.fresh, schema != null) { if (initial == null && style?.fresh == true && schema != null) initial = watchValues }
    val restored = stringResource(R.string.msg_face_restored)
    val undo = stringResource(R.string.button_undo)
    val setAll = { wanted: Map<String, StyleValue> ->
        // One change of them all, kept as the user's word like any other until the watch has answered it
        link.setFaceStyle(faceId, wanted.values.toList())?.let { request ->
            pending.clear()
            wanted.forEach { (setting, value) -> pending[setting] = request to value }
            unsettled = true
            changes++
        }
        Unit
    }
    val restore = {
        val back = initial
        // What the user sees, a change not answered yet included
        val before = values
        if (back != null && connected) {
            setAll(back)
            messageScope.launch {
                snackbars.currentSnackbarData?.dismiss()
                if (snackbars.showSnackbar(restored, actionLabel = undo, duration = SnackbarDuration.Short) == SnackbarResult.ActionPerformed) setAll(before)
            }
        }
        Unit
    }

    var expanded by rememberSaveable { mutableStateOf<String?>(null) }
    // The pictures of the face in combinations of its options, by the whole combination each shows: asked for once and
    // kept for the page's life. Asked and not answered yet; drawn; and how often the watch answered without one (it is
    // asked once more, then the option goes without)
    val asked = remember { mutableStateMapOf<String, Int>() }
    val drawn = remember { mutableStateMapOf<String, String>() }
    val missed = remember { mutableStateMapOf<String, Int>() }
    LaunchedEffect(previews) {
        asked.entries.filter { it.value in previews }.forEach { (key, token) ->
            val hash = previews[token]
            if (hash != null) drawn[key] = hash else missed[key] = (missed[key] ?: 0) + 1
            asked.remove(key)
        }
    }
    // What was asked in a session that is gone is never answered
    LaunchedEffect(connected) { if (!connected) asked.clear() }
    // The face's own picture is the picture of the combination it has, once it is that again
    LaunchedEffect(face?.pictureHash, watchValues, unsettled, pending.isEmpty(), ready) {
        val current = face?.pictureHash
        if (ready && current != null && !unsettled && pending.isEmpty() && watchValues.isNotEmpty()) drawn[styleKey(watchValues.values)] = current
    }

    Column(Modifier.fillMaxSize()) {
        TopAppBar(
            title = { Text(face?.name ?: name.value.orEmpty(), maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.semantics { heading() }) },
            navigationIcon = { TooltipIconButton(R.drawable.ic_arrow_back, stringResource(R.string.content_description_back), onBack) },
            actions = {
                TextButton(onClick = restore, enabled = ready && initial != null && initial != watchValues) { Text(stringResource(R.string.button_restore_face)) }
            },
        )
        if (!connected) NotConnectedLine()
        if (face == null) {
            // Nothing known of the faces in this run of the app (the page came back with the app): as the faces page
            if (known == null && connected) {
                Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) { LoadingIndicator(Modifier.size(48.dp)) }
            } else if (known == null) {
                EmptyState(R.drawable.ic_watch_off, stringResource(R.string.desc_no_faces))
            }
            return@Column
        }
        // Pinned: the face stays in view while the options under it scroll and change
        Column(Modifier.fillMaxWidth().padding(top = 4.dp, bottom = 16.dp), horizontalAlignment = Alignment.CenterHorizontally) {
            FacePicture(
                face.pictureHash,
                140.dp,
                badge = when {
                    setting || (busy && ready) -> FaceBadge.BUSY
                    failed -> FaceBadge.FAILED
                    else -> FaceBadge.NONE
                },
            )
            if (setting) {
                Spacer(Modifier.size(8.dp))
                Text(
                    stringResource(R.string.label_face_setting),
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite },
                )
            }
        }
        if (failed) {
            Column(Modifier.fillMaxWidth().padding(horizontal = 32.dp), horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(stringResource(R.string.label_face_not_working), style = MaterialTheme.typography.titleLarge, color = MaterialTheme.colorScheme.error)
                Text(stringResource(R.string.msg_face_failed_edit), style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant, textAlign = TextAlign.Center)
            }
            return@Column
        }
        val rows = schema?.shown(values).orEmpty()
        val enabled = ready && !setting
        if (ready && schema == null) {
            // The face runs and hasn't said its settings yet
            Box(Modifier.fillMaxWidth().padding(top = 16.dp), contentAlignment = Alignment.Center) { LoadingIndicator(Modifier.size(48.dp)) }
            return@Column
        }
        LazyColumn(
            modifier = Modifier.fillMaxSize(),
            contentPadding = PaddingValues(start = 16.dp, end = 16.dp, bottom = 24.dp + WindowInsets.navigationBars.asPaddingValues().calculateBottomPadding()),
        ) {
            itemsIndexed(rows, key = { _, row -> "setting ${row.first.id}" }, contentType = { _, row -> row.first.kind }) { index, (item, depth) ->
                val shapes = groupShapes(index, rows.size)
                val value = values[item.id]
                // A setting that belongs to an option of another stands in from it
                Box(Modifier.animateItem().padding(start = 16.dp * depth, bottom = if (index < rows.lastIndex) SETTINGS_ROW_GAP else 0.dp)) {
                    when (item.styleKind) {
                        StyleKind.BOOLEAN -> SwitchSetting(shapes, item, value?.bool == true, enabled) { change(StyleValue(item.id, bool = it)) }
                        StyleKind.LONG_RANGE -> SettingsSliderRow(
                            shapes,
                            item.name,
                            saved = (value?.long ?: item.longMin).coerceIn(item.longMin, item.longMax).toFloat(),
                            range = item.longMin.toFloat()..item.longMax.toFloat(),
                            // A step for each whole number, where they are few enough to be told apart
                            steps = (item.longMax - item.longMin - 1).takeIf { it in 0..98 }?.toInt() ?: 0,
                            valueText = { NumberFormat.getIntegerInstance().format(Math.round(it)) },
                            onChange = { change(StyleValue(item.id, long = Math.round(it).toLong())) },
                            enabled = enabled,
                            version = resolved[item.id] ?: 0,
                        )
                        StyleKind.DOUBLE_RANGE -> SettingsSliderRow(
                            shapes,
                            item.name,
                            saved = (value?.double ?: item.doubleMin).coerceIn(item.doubleMin, item.doubleMax).toFloat(),
                            range = item.doubleMin.toFloat()..item.doubleMax.toFloat(),
                            steps = 0,
                            valueText = { NumberFormat.getNumberInstance().apply { maximumFractionDigits = 2 }.format(it) },
                            // Within the face's own ends: a float's nearest value may lie just past one (review)
                            onChange = { change(StyleValue(item.id, double = it.toDouble().coerceIn(item.doubleMin, item.doubleMax))) },
                            enabled = enabled,
                            version = resolved[item.id] ?: 0,
                        )
                        else -> {
                            val chosen = item.options.firstOrNull { it.id == value?.option }
                            when {
                                item.options.size == 1 -> SingleSetting(shapes, item, chosen ?: item.options.first())
                                item.options.size <= 3 && item.options.all { it.name.isNotEmpty() && it.name.length <= SHORT_NAME } ->
                                    ToggleSetting(shapes, item, chosen, enabled) { change(StyleValue(item.id, option = it.id)) }
                                else -> ListSetting(
                                    shapes = shapes,
                                    setting = item,
                                    chosen = chosen,
                                    expanded = expanded == item.id,
                                    enabled = enabled,
                                    onToggle = { expanded = if (expanded == item.id) null else item.id },
                                ) { option ->
                                    val isChosen = option.id == chosen?.id
                                    FaceOption(option.name, isChosen, enabled, onClick = { if (!isChosen) change(StyleValue(item.id, option = option.id)) }) {
                                        // The face as it would be with this option – for the chosen one, as it is: every
                                        // combination has its picture, asked of the watch once for the options in view, a
                                        // few at a time, and kept (the look just left is there when the user goes back)
                                        val wanted = values + (item.id to StyleValue(item.id, option = option.id))
                                        val key = styleKey(wanted.values)
                                        LaunchedEffect(key, key in asked, key in drawn, ready, asked.size) {
                                            // Counted here, at the asking: the options of one frame don't all see the same room (review)
                                            if (ready && key !in asked && key !in drawn && (missed[key] ?: 0) < PREVIEW_TRIES && asked.size < PREVIEWS_AT_ONCE) {
                                                link.previewFace(faceId, wanted.values.toList())?.let { asked[key] = it }
                                            }
                                        }
                                        val image = rememberFaceImage(drawn[key] ?: face.pictureHash.takeIf { isChosen && !unsettled })
                                        val icon = option.iconHash
                                        when {
                                            image != null -> FacePicture(image, 60.dp)
                                            // Not drawn yet, or the watch couldn't: the face's own icon for the option, when it has one
                                            icon != null -> OptionIcon(icon, 28)
                                            else -> Unit
                                        }
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }
    }
}

/** One of a list, with more options than fit a row (SPEC §6.2): the row shows the chosen one and opens in place to a strip of the options. */
@Composable
private fun ListSetting(shapes: ListItemShapes, setting: StyleSetting, chosen: StyleOption?, expanded: Boolean, enabled: Boolean, onToggle: () -> Unit, option: @Composable (StyleOption) -> Unit) {
    Surface(shape = shapes.shape, color = MaterialTheme.colorScheme.surfaceContainer, modifier = Modifier.fillMaxWidth()) {
        Column {
            Row(
                Modifier.fillMaxWidth().clickable(enabled = enabled, role = Role.Button, onClick = onToggle).heightIn(min = 56.dp).padding(horizontal = 16.dp, vertical = 12.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                Column(Modifier.weight(1f)) {
                    // The face's own words, the only ones there are: they wrap rather than end in an ellipsis (SPEC §6.8)
                    Text(setting.name, style = MaterialTheme.typography.bodyLarge, maxLines = 2, overflow = TextOverflow.Ellipsis)
                    chosen?.let { Text(it.name, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 2, overflow = TextOverflow.Ellipsis) }
                    if (setting.description.isNotEmpty()) Text(setting.description, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
                chosen?.iconHash?.let { OptionIcon(it, 24) }
                Icon(painterResource(if (expanded) R.drawable.ic_expand_less else R.drawable.ic_expand_more), contentDescription = null, tint = MaterialTheme.colorScheme.onSurfaceVariant)
            }
            AnimatedVisibility(
                expanded,
                enter = expandVertically(MaterialTheme.motionScheme.defaultSpatialSpec()),
                exit = shrinkVertically(MaterialTheme.motionScheme.defaultSpatialSpec()),
            ) {
                // The chosen one in view when the row opens
                val strip = rememberLazyListState(initialFirstVisibleItemIndex = setting.options.indexOfFirst { it.id == chosen?.id }.coerceAtLeast(0))
                LazyRow(
                    state = strip,
                    modifier = Modifier.fillMaxWidth().selectableGroup(),
                    contentPadding = PaddingValues(start = 12.dp, end = 12.dp, bottom = 8.dp),
                    horizontalArrangement = Arrangement.spacedBy(4.dp),
                ) {
                    items(setting.options, key = { it.id }) { option(it) }
                }
            }
        }
    }
}

/** One of two or three with short names: connected buttons in the row itself (Keyboard's choice row; decisions-m3 item 4). */
@Composable
private fun ToggleSetting(shapes: ListItemShapes, setting: StyleSetting, chosen: StyleOption?, enabled: Boolean, onChoose: (StyleOption) -> Unit) {
    SegmentedListItem(shapes = shapes, colors = settingsRowColors()) {
        Column(verticalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.padding(vertical = 4.dp)) {
            Text(setting.name)
            Row(Modifier.fillMaxWidth().selectableGroup(), horizontalArrangement = Arrangement.spacedBy(ButtonGroupDefaults.ConnectedSpaceBetween)) {
                setting.options.forEachIndexed { index, option ->
                    ToggleButton(
                        checked = option.id == chosen?.id,
                        onCheckedChange = { if (it) onChoose(option) },
                        enabled = enabled,
                        shapes = when (index) {
                            0 -> ButtonGroupDefaults.connectedLeadingButtonShapes()
                            setting.options.lastIndex -> ButtonGroupDefaults.connectedTrailingButtonShapes()
                            else -> ButtonGroupDefaults.connectedMiddleButtonShapes()
                        },
                        // One container level above the row: M3's unchecked surfaceContainer is the row's own color
                        colors = ToggleButtonDefaults.colors(containerColor = MaterialTheme.colorScheme.surfaceContainerHighest),
                        modifier = Modifier.weight(1f).semantics { role = Role.RadioButton },
                    ) {
                        Text(option.name, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    }
                }
            }
        }
    }
}

/** On or off: the family's switch row, the face's description as its second line. */
@Composable
private fun SwitchSetting(shapes: ListItemShapes, setting: StyleSetting, on: Boolean, enabled: Boolean, onChange: (Boolean) -> Unit) {
    SegmentedListItem(
        checked = on,
        onCheckedChange = onChange,
        enabled = enabled,
        shapes = shapes,
        colors = settingsRowColors(),
        trailingContent = { Switch(checked = on, onCheckedChange = null, enabled = enabled) },
        supportingContent = setting.description.takeIf { it.isNotEmpty() }?.let { { Text(it) } },
    ) {
        Text(setting.name)
    }
}

/** A setting with one option has nothing to choose: the row says what it is. */
@Composable
private fun SingleSetting(shapes: ListItemShapes, setting: StyleSetting, option: StyleOption) {
    SegmentedListItem(shapes = shapes, colors = settingsRowColors(), supportingContent = { Text(option.name) }) {
        Text(setting.name)
    }
}

/** An icon of the face's own for an option, as it is – content, like an app's icon –, [size] dp across; nothing until it comes. */
@Composable
private fun OptionIcon(hash: String, size: Int) {
    val image = rememberFaceImage(hash)
    Box(Modifier.size(size.dp)) {
        if (image != null) Image(image, contentDescription = null, modifier = Modifier.fillMaxSize())
    }
}
