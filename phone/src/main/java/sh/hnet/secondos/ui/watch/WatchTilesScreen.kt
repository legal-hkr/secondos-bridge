@file:OptIn(ExperimentalMaterial3ExpressiveApi::class)

package sh.hnet.secondos.ui.watch

import android.os.SystemClock
import androidx.compose.foundation.Image
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.ExperimentalMaterial3ExpressiveApi
import androidx.compose.material3.Icon
import androidx.compose.material3.ListItemDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.SegmentedListItem
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ColorFilter
import androidx.compose.ui.graphics.ColorMatrix
import androidx.compose.ui.graphics.drawOutline
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.translate
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.CustomAccessibilityAction
import androidx.compose.ui.semantics.customActions
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.delay
import sh.hnet.secondos.R
import sh.hnet.secondos.SecondOSApplication
import sh.hnet.secondos.link.LinkState
import sh.hnet.secondos.protocol.wire.OptionChoice
import sh.hnet.secondos.protocol.wire.OptionKeys
import sh.hnet.secondos.ui.components.LazySettingsPage
import sh.hnet.secondos.ui.components.RowIconCircle
import sh.hnet.secondos.ui.components.SETTINGS_GROUP_GAP
import sh.hnet.secondos.ui.components.SETTINGS_PAGE_PADDING
import sh.hnet.secondos.ui.components.SETTINGS_ROW_GAP
import sh.hnet.secondos.ui.components.SettingsGroupHeader
import sh.hnet.secondos.ui.components.dragHandle
import sh.hnet.secondos.ui.components.groupShapes
import sh.hnet.secondos.ui.components.moveActions
import sh.hnet.secondos.ui.components.rememberReorderState
import sh.hnet.secondos.ui.components.reorderableItem
import sh.hnet.secondos.ui.components.settingsRowColors

/**
 * The tiles beside the watch face (tiles SPEC §6.2, board T07), as Music's page "Library views" (owner): one list on
 * one canvas – the visible tiles, the header "Ukryte" as a border, the hidden ones –, its rows dragged by their
 * handles; a row's place says both the order and whether the tile is seen. The watch keeps the tiles: it gets the whole
 * new order when a row is dropped, and what it says of them otherwise leads. Unlike in Music the last visible one can
 * be hidden too, the face is always there.
 */
@Composable
fun WatchTilesScreen(onBack: () -> Unit) {
    val app = LocalContext.current.applicationContext as SecondOSApplication
    val state by app.link.state.collectAsState()
    val options by app.link.options.collectAsState()
    val report by app.link.optionsReport.collectAsState()
    val connected = state == LinkState.Connected
    val told = options.firstOrNull { it.key == OptionKeys.TILES }
    // The option can be gone for a moment, as the watch's launcher starts again: what was known of it stays on the page
    var option by remember { mutableStateOf(told) }
    if (told != null) option = told
    val reported = option?.listValue?.values
    val choices = watchChoices(option)
    val tiles = remember(choices) { choices.orEmpty().associateBy { it.value } }
    val all = remember(choices) { choices?.map { it.value } }
    // Not before the session's first report: the whole order is sent, and one made on what an earlier session said would undo a change made on the watch since
    val enabled = connected && report.fresh && told != null && told.available && told.writable && all != null
    val haptics = LocalHapticFeedback.current
    val list = rememberLazyListState()

    // Local rows while dragging, filled at once so the first frame isn't empty; the watch's word leads otherwise – once
    // it has caught up with what was last sent, so that a dropped row doesn't snap back until the answer is here
    val rows = remember { mutableStateListOf<String>().apply { if (reported != null && all != null) addAll(TileRows.rows(reported, all)) } }
    var pending by remember { mutableStateOf<List<String>?>(null) }
    var pendingSince by remember { mutableLongStateOf(0L) }
    // The report the order was sent after: only one that came later can be the answer
    var pendingAfter by remember { mutableIntStateOf(0) }
    var held by remember { mutableStateOf(emptyList<String>()) }
    fun put(new: List<String>) {
        if (rows.toList() == new) return
        rows.clear()
        rows.addAll(new)
    }
    fun save(new: List<String>) {
        // Gone meanwhile: the watch's last word is back with the next look at it, below
        if (!enabled || reported == null) return
        put(new)
        val order = TileRows.order(new, reported)
        if (order == (pending ?: reported)) return
        pending = order
        pendingSince = SystemClock.uptimeMillis()
        pendingAfter = report.number
        app.link.setOption(OptionKeys.TILES, listValue = order)
    }
    val reorder = rememberReorderState(
        listState = list,
        // A row passes tiles and the border: past the border a tile is hidden or shown
        canMove = { key -> key in rows },
        onStart = {
            held = rows.toList()
            haptics.performHapticFeedback(HapticFeedbackType.LongPress)
        },
        onMove = { from, to -> put(TileRows.moved(rows.toList(), from as String, to as String)) },
        // Put back where it was: no change, and the watch's word leads
        onDrop = { if (rows.toList() != held) save(rows.toList()) },
    )
    LaunchedEffect(reported, all, connected, pending, report.number, reorder.draggedKey) {
        // A change made on the watch waits until the row is dropped; what was dropped wins
        if (reorder.draggedKey != null || reported == null || all == null) return@LaunchedEffect
        if (connected && pending != null && (pending != reported || report.number == pendingAfter)) {
            // Its answer restarts this effect sooner; past the wait the watch leads whatever it says
            val left = ANSWER_MS - (SystemClock.uptimeMillis() - pendingSince)
            if (left > 0) delay(left)
        }
        pending = null
        put(TileRows.rows(reported, all, rows.toList()))
    }
    val visible = TileRows.visible(rows)
    val hidden = TileRows.hidden(rows)

    // One shape drawn behind the list from the first header to the canvas's end – their places, not the rows', so it
    // stays whole while rows move or an empty field fades (Music's)
    val canvas = MaterialTheme.colorScheme.surfaceContainerLowest
    val corners = MaterialTheme.shapes.large
    val canvasBehind: DrawScope.() -> Unit = {
        val info = list.layoutInfo
        val items = info.visibleItemsInfo
        val shift = -info.viewportStartOffset
        // Scrolled past an end: that end lies out of view, a little beyond the list's edge so its corners don't show
        val top = (items.firstOrNull { it.key == ORDER_HEADER }?.offset ?: -size.height.toInt()) + shift
        val bottom = (items.firstOrNull { it.key == CANVAS_END }?.let { it.offset + it.size } ?: (2 * size.height).toInt()) + shift
        if (items.isNotEmpty()) {
            val side = SETTINGS_PAGE_PADDING.toPx()
            val outline = corners.createOutline(Size(size.width - 2 * side, (bottom - top).toFloat()), layoutDirection, this)
            translate(side, top.toFloat()) { drawOutline(outline, canvas) }
        }
    }

    LazySettingsPage(
        title = stringResource(R.string.title_tiles),
        onBack = onBack,
        state = list,
        pinned = if (connected) null else { { NotConnectedLine() } },
        listBackground = canvasBehind,
    ) {
        // Nothing before the watch has said what there is: "none visible" would be a lie
        if (rows.isEmpty()) return@LazySettingsPage
        item(key = ORDER_HEADER, contentType = "header") {
            Box(Modifier.padding(start = CANVAS_INSET, end = CANVAS_INSET, top = 16.dp)) { SettingsGroupHeader(stringResource(R.string.header_order)) }
        }
        if (visible.isEmpty()) item(key = NONE_VISIBLE, contentType = "none") { EmptyField(stringResource(R.string.msg_no_visible_tiles), Modifier.animateItem()) }
        items(rows.toList(), key = { it }, contentType = { if (it == TileRows.BORDER) "header" else "tile" }) { row ->
            if (row == TileRows.BORDER) {
                // The border: a group header rows can pass
                Box(Modifier.animateItem().padding(start = CANVAS_INSET, end = CANVAS_INSET, top = SETTINGS_GROUP_GAP)) {
                    SettingsGroupHeader(stringResource(R.string.header_tiles_hidden))
                }
                return@items
            }
            val id = TileRows.tile(row)
            val isHidden = id !in visible
            val group = if (isHidden) hidden else visible
            val position = group.indexOf(id)
            val actions = if (enabled) tileActions(id, visible, hidden) { save(it) } else emptyList()
            // The gap goes outside the lifted layer, so the shadow falls only under the row
            Box(
                Modifier
                    .then(if (reorder.isLifted(row)) Modifier else Modifier.animateItem())
                    .padding(start = CANVAS_INSET, end = CANVAS_INSET, bottom = if (position < group.lastIndex) SETTINGS_ROW_GAP else 0.dp)
                    .reorderableItem(reorder, row, liftedShape = LIFTED_SHAPE, liftedElevation = 1.dp),
            ) {
                TileRow(
                    tiles[id], position, group.size, dragged = reorder.isLifted(row), hidden = isHidden, enabled = enabled,
                    modifier = Modifier.semantics { customActions = actions },
                    handleModifier = if (enabled) Modifier.dragHandle(reorder, row) else Modifier,
                )
            }
        }
        if (hidden.isEmpty()) item(key = NONE_HIDDEN, contentType = "none") { EmptyField(stringResource(R.string.msg_no_hidden_tiles), Modifier.animateItem()) }
        // The canvas's bottom margin, and where the shape behind the list ends
        item(key = CANVAS_END, contentType = "end") { Spacer(Modifier.height(CANVAS_INSET)) }
    }
}

/**
 * TalkBack's actions on a tile (dragging has no screen reader gesture): Move up/down among the visible ones – the
 * hidden have no order of their own –, and Hide or Show (to the end of the visible ones). [apply] gets the new rows.
 */
@Composable
private fun tileActions(id: String, visible: List<String>, hidden: List<String>, apply: (List<String>) -> Unit): List<CustomAccessibilityAction> {
    val position = visible.indexOf(id)
    if (position < 0) {
        return listOf(CustomAccessibilityAction(stringResource(R.string.label_show_tile)) { apply(TileRows.of(visible + id, hidden - id)); true })
    }
    val moves = moveActions(position, visible.size) { to -> apply(TileRows.of(visible.toMutableList().apply { add(to, removeAt(position)) }, hidden)) }
    return moves + CustomAccessibilityAction(stringResource(R.string.label_hide_tile)) { apply(TileRows.of(visible - id, listOf(id) + hidden)); true }
}

/** One tile in the list: its icon, its name and whose it is, the drag handle; lifted while dragged, a hidden one muted. */
@Composable
private fun TileRow(tile: OptionChoice?, position: Int, count: Int, dragged: Boolean, hidden: Boolean, enabled: Boolean, modifier: Modifier = Modifier, handleModifier: Modifier = Modifier) {
    val lifted = LIFTED_SHAPE
    SegmentedListItem(
        onClick = {},
        enabled = enabled,
        shapes = if (dragged) {
            ListItemDefaults.shapes(shape = lifted, selectedShape = lifted, pressedShape = lifted, focusedShape = lifted, hoveredShape = lifted, draggedShape = lifted)
        } else groupShapes(position, count),
        colors = if (dragged) ListItemDefaults.segmentedColors(containerColor = MaterialTheme.colorScheme.surfaceContainerHigh) else settingsRowColors(),
        leadingContent = { TileIcon(tile, hidden) },
        trailingContent = {
            Box(handleModifier.size(48.dp), contentAlignment = Alignment.Center) {
                Icon(painterResource(R.drawable.ic_drag_indicator), contentDescription = null)
            }
        },
        supportingContent = tile?.detail?.takeIf { it.isNotEmpty() }?.let { { Text(it, maxLines = 1, overflow = TextOverflow.Ellipsis) } },
        modifier = modifier.fillMaxWidth(),
    ) {
        // The colors of a disabled row are the component's
        Text(tile?.let { choiceName(it) }.orEmpty(), maxLines = 2, overflow = TextOverflow.Ellipsis, color = if (hidden && enabled) MaterialTheme.colorScheme.onSurfaceVariant else Color.Unspecified)
    }
}

/** A tile's icon, the watch's: a sign in the row's avatar as the app's own icons are, or a picture as it is; a hidden tile's muted, a picture gray. */
@Composable
private fun TileIcon(tile: OptionChoice?, hidden: Boolean) {
    val image = watchImage(tile?.iconHash)
    if (image != null && tile?.sign == false) {
        Image(image, contentDescription = null, modifier = Modifier.size(40.dp), colorFilter = if (hidden) GRAY else null)
        return
    }
    RowIconCircle(muted = hidden) {
        if (image != null) {
            Icon(image, contentDescription = null, modifier = Modifier.size(24.dp), tint = if (hidden) MaterialTheme.colorScheme.onSurfaceVariant else MaterialTheme.colorScheme.onPrimaryContainer)
        }
    }
}

/**
 * A group without tiles, not one more row: Music's empty field – an empty outlined container as M3's OutlinedCard, 1 dp
 * outlineVariant, no fill, the rows' corners, as tall as a row –, nothing to tap. A row dragged over the border takes
 * its place.
 */
@Composable
private fun EmptyField(text: String, modifier: Modifier) {
    Box(
        modifier
            .padding(horizontal = CANVAS_INSET)
            .fillMaxWidth()
            .heightIn(min = 56.dp)
            .border(1.dp, MaterialTheme.colorScheme.outlineVariant, groupShapes(0, 1).shape),
        contentAlignment = Alignment.Center,
    ) {
        Text(
            text,
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            textAlign = TextAlign.Center,
            modifier = Modifier.padding(horizontal = 16.dp, vertical = 8.dp),
        )
    }
}

// The list's other rows; no tile's key can equal them (TileRows.of)
private const val ORDER_HEADER = "order-header"
private const val NONE_VISIBLE = "none-visible"
private const val NONE_HIDDEN = "none-hidden"
private const val CANVAS_END = "canvas-end"

/** How long a dropped order waits for the watch to say it before the watch leads again: well beyond an answer's usual way. */
private const val ANSWER_MS = 3_000L

/** The canvas's margin around its rows: the headers' text then lines up with the rows'. */
private val CANVAS_INSET = 8.dp

/** A lifted row, as Music's: radius 16. */
private val LIFTED_SHAPE = RoundedCornerShape(16.dp)

private val GRAY = ColorFilter.colorMatrix(ColorMatrix().apply { setToSaturation(0f) })
