@file:OptIn(ExperimentalMaterial3ExpressiveApi::class, ExperimentalMaterial3Api::class)

package sh.hnet.secondos.ui.watch

import android.bluetooth.BluetoothAdapter
import android.content.Intent
import android.provider.Settings
import android.text.format.DateFormat
import android.text.format.DateUtils
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.annotation.DrawableRes
import androidx.compose.animation.Crossfade
import androidx.compose.animation.animateColorAsState
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.asPaddingValues
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.ContainedLoadingIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.ExperimentalMaterial3ExpressiveApi
import androidx.compose.material3.Icon
import androidx.compose.material3.LargeFlexibleTopAppBar
import androidx.compose.material3.MaterialShapes
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.SegmentedListItem
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.material3.toShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.unit.dp
import androidx.core.net.toUri
import androidx.lifecycle.compose.LifecycleResumeEffect
import java.time.ZoneId
import sh.hnet.secondos.Compatibility
import sh.hnet.secondos.R
import sh.hnet.secondos.SecondOSApplication
import sh.hnet.secondos.link.LinkState
import sh.hnet.secondos.link.WatchRecord
import sh.hnet.secondos.protocol.wire.DeviceState
import sh.hnet.secondos.protocol.wire.FacePhase
import sh.hnet.secondos.protocol.wire.WatchFace
import sh.hnet.secondos.protocol.wire.WatchTimeStatus
import sh.hnet.secondos.ui.components.ConfirmDestructiveDialog
import sh.hnet.secondos.ui.components.DestructiveButton
import sh.hnet.secondos.ui.components.DndAccessCard
import sh.hnet.secondos.ui.components.NotificationAccessCard
import sh.hnet.secondos.ui.components.rememberDndAccess
import sh.hnet.secondos.ui.components.ProblemCard
import sh.hnet.secondos.ui.components.SettingsGroup
import sh.hnet.secondos.ui.components.SettingsNavigationRow
import sh.hnet.secondos.ui.components.TooltipIconButton
import sh.hnet.secondos.ui.components.rememberNotificationAccess
import sh.hnet.secondos.ui.components.settingsRowColors
import sh.hnet.secondos.ui.faces.FaceBadge
import sh.hnet.secondos.ui.faces.FacePicture
import sh.hnet.secondos.ui.faces.rememberFaceImage
import sh.hnet.secondos.ui.health.written

/**
 * The watch's page, home (SPEC §4.7): the watch's name in the large bar, the hero with the connection state, the
 * problem cards, the watch's sections, "Forget watch" last.
 */
@Composable
fun WatchScreen(
    onOpenSettings: () -> Unit,
    onOpenNotifications: () -> Unit,
    onOpenReplies: () -> Unit,
    onOpenFaces: () -> Unit,
    onOpenHealth: () -> Unit,
    onOpenWatchSettings: () -> Unit,
    onForgotten: (message: String) -> Unit,
    onAddAgain: () -> Unit,
) {
    val context = LocalContext.current
    val app = context.applicationContext as SecondOSApplication
    val link = app.link
    val state by link.state.collectAsState()
    val record by link.record.collectAsState()
    val device by link.watchDevice.collectAsState()
    val faces by link.faces.collectAsState()
    val facesSpoken by link.facesSpoken.collectAsState()
    val choices by app.choices.state.collectAsState()
    val replies by app.replies.state.collectAsState()
    val health by app.health.state.collectAsState()
    val notificationAccess = rememberNotificationAccess()
    val dndAccess = rememberDndAccess()
    var forgetting by rememberSaveable { mutableStateOf(false) }

    // On screen the app tries to connect even without the system's presence report (LOGIKA-2 §4)
    LifecycleResumeEffect(Unit) {
        link.onVisible(true)
        // Health Connect's permissions are taken away on its own pages: looked at again whenever this one is back
        app.health.refresh()
        onPauseOrDispose { link.onVisible(false) }
    }

    val watch = record ?: return
    val name = watch.name ?: stringResource(R.string.header_watch)
    val scrollBehavior = TopAppBarDefaults.exitUntilCollapsedScrollBehavior()
    Column(Modifier.fillMaxSize()) {
        LargeFlexibleTopAppBar(
            title = { Text(name, maxLines = 2) },
            subtitle = watch.model?.let { model -> { Text(listOfNotNull(watch.manufacturer, model).joinToString(" ")) } },
            actions = { TooltipIconButton(R.drawable.ic_settings, stringResource(R.string.content_description_settings), onOpenSettings) },
            scrollBehavior = scrollBehavior,
        )
        Column(
            Modifier
                .fillMaxSize()
                .nestedScroll(scrollBehavior.nestedScrollConnection)
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 16.dp)
                .padding(bottom = 24.dp + WindowInsets.navigationBars.asPaddingValues().calculateBottomPadding()),
            verticalArrangement = Arrangement.spacedBy(16.dp),
        ) {
            val face = faces?.let { known -> known.state.faces.firstOrNull { it.id == known.state.current } }
            Hero(state, watch, device, face, faces?.state?.facePhase, onOpenFaces)
            // The Do Not Disturb card only while it is shared (SPEC §4.7.4), and not beside the notification access card:
            // Android takes that access away with notification access, and giving that one back brings it back
            ProblemCards(state, notificationAccess, dndAccess = dndAccess || !notificationAccess || choices?.dndTogether != true, onAddAgain = { link.forgetThen(onAddAgain) })
            SettingsGroup(stringResource(R.string.header_on_watch)) {
                // The watch's faces (faces SPEC §4.2), with the last known current one; not for a watch that doesn't speak of them
                if (facesSpoken != false) {
                    row { shapes -> SettingsNavigationRow(shapes, R.drawable.ic_watch, stringResource(R.string.title_faces), supporting = face?.name, onClick = onOpenFaces) }
                }
                row { shapes ->
                    val off = choices?.disabled?.size ?: 0
                    SettingsNavigationRow(
                        shapes,
                        if (notificationAccess) R.drawable.ic_notifications else R.drawable.ic_notifications_off,
                        stringResource(R.string.label_notifications),
                        supporting = when {
                            !notificationAccess -> stringResource(R.string.value_no_access)
                            off == 0 -> stringResource(R.string.value_all_apps)
                            else -> pluralStringResource(R.plurals.value_apps_off, off, off)
                        },
                        error = !notificationAccess,
                        onClick = onOpenNotifications,
                    )
                }
                row { shapes ->
                    val count = replies?.size ?: 0
                    SettingsNavigationRow(
                        shapes,
                        R.drawable.ic_quickreply,
                        stringResource(R.string.label_quick_replies),
                        supporting = replies?.let { pluralStringResource(R.plurals.value_replies, count, count) },
                        onClick = onOpenReplies,
                    )
                }
                // What the watch measured, on its way to Health Connect (SPEC §4.7.3, §4.15): "Dane o zdrowiu"
                row { shapes ->
                    val missing = health?.let { it.nothingPermitted || it.partlyPermitted } == true
                    SettingsNavigationRow(
                        shapes,
                        R.drawable.ic_monitor_heart,
                        stringResource(R.string.label_health),
                        supporting = health?.let {
                            when {
                                it.nothingPermitted -> stringResource(R.string.value_no_permissions)
                                it.partlyPermitted -> stringResource(R.string.value_some_permissions)
                                !it.on -> stringResource(R.string.value_health_off)
                                it.lastWritten == 0L -> stringResource(R.string.value_health_no_data)
                                else -> stringResource(R.string.value_health_last, written(context, it.lastWritten))
                            }
                        },
                        error = missing,
                        onClick = onOpenHealth,
                    )
                }
            }
            SettingsGroup(stringResource(R.string.header_watch)) {
                // The watch's own settings, in the order of its Settings (owner, 19 Dec 2026). What the watch says of
                // itself – its software, its time and zone – is in them, under "Informacje" (owner, 20 Dec 2026)
                row { shapes -> SettingsNavigationRow(shapes, R.drawable.ic_settings, stringResource(R.string.title_settings), onClick = onOpenWatchSettings) }
            }
            // The page's one destructive action: the family's DestructiveButton (owner, 17 Dec 2026), not a list row
            DestructiveButton(stringResource(R.string.label_forget_watch), R.drawable.ic_link_off, { forgetting = true }, Modifier.padding(top = 8.dp))
        }
    }

    if (forgetting) {
        val message = stringResource(R.string.msg_watch_forgotten, name)
        val text = if (state == LinkState.Connected) stringResource(R.string.dialog_forget_text, name) else stringResource(R.string.dialog_forget_text_offline, name)
        ConfirmDestructiveDialog(
            icon = R.drawable.ic_link_off,
            title = stringResource(R.string.dialog_forget_title),
            text = AnnotatedString(text),
            confirmLabel = stringResource(R.string.button_forget),
            onConfirm = {
                forgetting = false
                link.forgetThen { onForgotten(message) }
            },
            onDismiss = { forgetting = false },
        )
    }
}

/**
 * The hero (SPEC §4.7.1–§4.7.2): the shape carries the state, its line, one detail line. Connected, the face on the
 * wrist takes the shape's place once its picture is here, and opens the faces (faces SPEC §4.2); every other state
 * keeps its shape – a face would look like a live watch.
 */
@Composable
private fun Hero(state: LinkState, watch: WatchRecord, device: DeviceState?, face: WatchFace?, phase: FacePhase?, onOpenFaces: () -> Unit) {
    val context = LocalContext.current
    val (good, icon) = when (state) {
        LinkState.Connected -> true to R.drawable.ic_watch
        LinkState.Forgotten -> null to R.drawable.ic_link_off
        LinkState.BluetoothOff, LinkState.NoPermission -> false to R.drawable.ic_bluetooth_disabled
        is LinkState.Mismatch -> false to R.drawable.ic_update
        else -> false to R.drawable.ic_watch_off
    }
    val title = when (state) {
        LinkState.Connected -> stringResource(R.string.label_connected)
        LinkState.Connecting -> stringResource(R.string.label_connecting)
        LinkState.BluetoothOff -> stringResource(R.string.label_bluetooth_off_state)
        LinkState.NoPermission, is LinkState.Mismatch -> stringResource(R.string.label_not_connected)
        LinkState.Forgotten -> stringResource(R.string.label_disconnected)
        else -> stringResource(R.string.label_out_of_range)
    }
    val detail = when (state) {
        LinkState.Connected -> device?.batteryLevel?.let {
            if (device.charging == true) stringResource(R.string.value_battery_charging, it) else stringResource(R.string.value_battery, it)
        }
        LinkState.Connecting, LinkState.Away -> watch.lastSeen.takeIf { it > 0 }?.let { stringResource(R.string.value_last_seen, lastSeen(context, it)) }
        else -> null
    }
    val container by animateColorAsState(
        when (good) {
            true -> MaterialTheme.colorScheme.primaryContainer
            null -> MaterialTheme.colorScheme.errorContainer
            false -> MaterialTheme.colorScheme.surfaceContainerHighest
        },
        MaterialTheme.motionScheme.defaultEffectsSpec(),
    )
    val content = when (good) {
        true -> MaterialTheme.colorScheme.onPrimaryContainer
        null -> MaterialTheme.colorScheme.onErrorContainer
        false -> MaterialTheme.colorScheme.onSurfaceVariant
    }
    Row(Modifier.fillMaxWidth().padding(top = 4.dp, bottom = 4.dp), verticalAlignment = Alignment.CenterVertically) {
        // The face's picture once it is here; with another face, the one before stays until the new one comes
        val image = rememberFaceImage(face?.pictureHash?.takeIf { state == LinkState.Connected })
        val named = face?.name.orEmpty()
        Crossfade(image, animationSpec = MaterialTheme.motionScheme.fastEffectsSpec()) { shown ->
            if (shown != null) {
                FacePicture(
                    shown,
                    88.dp,
                    badge = when (phase) {
                        FacePhase.STARTING -> FaceBadge.BUSY
                        FacePhase.FAILED -> FaceBadge.FAILED
                        else -> FaceBadge.NONE
                    },
                    onClick = onOpenFaces,
                    description = stringResource(R.string.content_description_faces, named),
                )
            } else if (state == LinkState.Connecting) {
                ContainedLoadingIndicator(Modifier.size(88.dp))
            } else {
                // Cookie 9 for a good or a forgotten state, a circle for an absent one
                val shape = if (good != false) MaterialShapes.Cookie9Sided.toShape() else MaterialShapes.Circle.toShape()
                Box(Modifier.size(88.dp).clip(shape).background(container), contentAlignment = Alignment.Center) {
                    Icon(painterResource(icon), contentDescription = null, tint = content, modifier = Modifier.size(44.dp))
                }
            }
        }
        Spacer(Modifier.width(20.dp))
        Column {
            Text(title, style = MaterialTheme.typography.titleLarge, modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite })
            detail?.let {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    if (state == LinkState.Connected) {
                        Icon(painterResource(batteryIcon(device)), contentDescription = null, tint = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.size(18.dp))
                        Spacer(Modifier.width(4.dp))
                    }
                    Text(it, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
            }
        }
    }
}

@DrawableRes
private fun batteryIcon(device: DeviceState?): Int {
    if (device?.charging == true) return R.drawable.ic_battery_charging_full
    val level = device?.batteryLevel ?: return R.drawable.ic_battery_full
    return when {
        level >= 95 -> R.drawable.ic_battery_full
        level >= 80 -> R.drawable.ic_battery_6_bar
        level >= 65 -> R.drawable.ic_battery_5_bar
        level >= 50 -> R.drawable.ic_battery_4_bar
        level >= 35 -> R.drawable.ic_battery_3_bar
        level >= 20 -> R.drawable.ic_battery_2_bar
        level >= 5 -> R.drawable.ic_battery_1_bar
        else -> R.drawable.ic_battery_0_bar
    }
}

/** "today, 8:15", "yesterday, 21:40", then the locale's short date (SPEC §4.7.2). */
private fun lastSeen(context: android.content.Context, time: Long): String {
    val clock = DateFormat.getTimeFormat(context).format(java.util.Date(time))
    return when {
        DateUtils.isToday(time) -> context.getString(R.string.value_today_at, clock)
        DateUtils.isToday(time + DateUtils.DAY_IN_MILLIS) -> context.getString(R.string.value_yesterday_at, clock)
        else -> DateUtils.formatDateTime(context, time, DateUtils.FORMAT_SHOW_DATE or DateUtils.FORMAT_NUMERIC_DATE)
    }
}

/** The time row of the watch's "Informacje" page: the zone the watch keeps, and whether it follows the phone. */
@Composable
internal fun timeLabel(status: WatchTimeStatus?): String {
    status ?: return stringResource(R.string.value_time_from_phone)
    val phone = ZoneId.systemDefault().id
    return if (status.zoneId == phone) stringResource(R.string.value_zone_same, phone) else stringResource(R.string.value_zone_watch, status.zoneId)
}

/** A row that only shows a value: no ripple, nothing to open. */
@Composable
internal fun InfoRow(shapes: androidx.compose.material3.ListItemShapes, @DrawableRes icon: Int, title: String, value: String) {
    SegmentedListItem(
        onClick = {},
        enabled = false,
        shapes = shapes,
        colors = settingsRowColors().copy(disabledContentColor = MaterialTheme.colorScheme.onSurface, disabledLeadingContentColor = MaterialTheme.colorScheme.onPrimaryContainer, disabledSupportingContentColor = MaterialTheme.colorScheme.onSurfaceVariant),
        leadingContent = { sh.hnet.secondos.ui.components.RowIcon(icon) },
        supportingContent = { Text(value) },
    ) {
        Text(title)
    }
}

/** The family's problem cards, worst first, 8 dp apart (SPEC §4.7.4): the link's one, then the missing notification access. */
@Composable
private fun ProblemCards(state: LinkState, notificationAccess: Boolean, dndAccess: Boolean, onAddAgain: () -> Unit) {
    val linkProblem = state == LinkState.Forgotten || state == LinkState.NoPermission || state == LinkState.BluetoothOff || state is LinkState.Mismatch
    if (!linkProblem && notificationAccess && dndAccess) return
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        LinkProblemCard(state, onAddAgain)
        if (!notificationAccess) NotificationAccessCard()
        if (!dndAccess) DndAccessCard()
    }
}

/** The card of what keeps the watch from connecting (SPEC §4.7.4); nothing for a state that is no problem. */
@Composable
private fun LinkProblemCard(state: LinkState, onAddAgain: () -> Unit) {
    val context = LocalContext.current
    val enable = rememberLauncherForActivityResult(ActivityResultContracts.StartActivityForResult()) { }
    val appPage = { context.startActivity(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, "package:${context.packageName}".toUri())) }
    when (state) {
        LinkState.Forgotten -> ProblemCard(R.drawable.ic_link_off, stringResource(R.string.title_watch_forgot), stringResource(R.string.msg_watch_forgot), stringResource(R.string.button_add_again), onAddAgain)
        LinkState.NoPermission -> ProblemCard(R.drawable.ic_bluetooth_disabled, stringResource(R.string.title_no_nearby_access), stringResource(R.string.msg_no_nearby_access), stringResource(R.string.button_open_settings), appPage)
        LinkState.BluetoothOff -> ProblemCard(R.drawable.ic_bluetooth_disabled, stringResource(R.string.title_bluetooth_off), stringResource(R.string.msg_bluetooth_off), stringResource(R.string.button_turn_on)) {
            enable.launch(Intent(BluetoothAdapter.ACTION_REQUEST_ENABLE))
        }
        is LinkState.Mismatch -> {
            val version = state.watchVersion ?: "?"
            if (state.watchIsNewer) {
                ProblemCard(R.drawable.ic_update, stringResource(R.string.title_update_app), stringResource(R.string.msg_update_app, version, Compatibility.MAX_SECONDOS), null, {})
            } else {
                ProblemCard(R.drawable.ic_update, stringResource(R.string.title_update_watch), stringResource(R.string.msg_update_watch, version, Compatibility.MIN_SECONDOS), null, {})
            }
        }
        else -> Unit
    }
}
