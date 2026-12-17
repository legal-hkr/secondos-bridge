package sh.hnet.secondos.ui.watch

import androidx.annotation.DrawableRes
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.material3.Icon
import androidx.compose.material3.ListItemShapes
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.SegmentedListItem
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import sh.hnet.secondos.R
import sh.hnet.secondos.SecondOSApplication
import sh.hnet.secondos.link.LinkState
import sh.hnet.secondos.protocol.wire.OptionKeys
import sh.hnet.secondos.protocol.wire.OptionValue
import sh.hnet.secondos.ui.components.NameDialog
import sh.hnet.secondos.ui.components.RowIcon
import sh.hnet.secondos.ui.components.SettingsGroup
import sh.hnet.secondos.ui.components.SettingsPage
import sh.hnet.secondos.ui.components.settingsRowColors

/** The longest watch name the watch keeps (SPEC §4.12.2). */
private const val NAME_LIMIT = 30

/**
 * The watch's options (SPEC §4.12.2), in pages opened from the watch's page as the watch's own Settings groups them
 * (owner, 17 Dec 2026: not mixed with the app's settings): the values the watch last reported, changes sent at once
 * and kept on the watch.
 */
@Composable
private fun WatchOptionsPage(title: String, onBack: () -> Unit, content: @Composable ColumnScope.(options: List<OptionValue>, connected: Boolean) -> Unit) {
    val app = LocalContext.current.applicationContext as SecondOSApplication
    val state by app.link.state.collectAsState()
    val options by app.link.options.collectAsState()
    val connected = state == LinkState.Connected
    SettingsPage(title = title, onBack = onBack, pinned = if (connected) null else { { NotConnectedLine() } }) {
        content(options, connected)
    }
}

/** Wyświetlacz: always-on (later), waking on wrist raise and on a tap. */
@Composable
fun WatchDisplayScreen(onBack: () -> Unit) {
    val link = (LocalContext.current.applicationContext as SecondOSApplication).link
    WatchOptionsPage(stringResource(R.string.label_watch_display), onBack) { options, connected ->
        fun option(key: String) = options.firstOrNull { it.key == key }
        SettingsGroup {
            option(OptionKeys.ALWAYS_ON)?.let { o -> row { shapes -> OptionRow(shapes, R.drawable.ic_visibility, stringResource(R.string.label_always_on), null, o, connected, link::setOption) } }
            option(OptionKeys.WRIST_RAISE)?.let { o -> row { shapes -> OptionRow(shapes, R.drawable.ic_screen_rotation_up, stringResource(R.string.label_wrist_raise), stringResource(R.string.label_wrist_raise_desc), o, connected, link::setOption) } }
            option(OptionKeys.TAP_TO_WAKE)?.let { o -> row { shapes -> OptionRow(shapes, R.drawable.ic_touch_app, stringResource(R.string.label_tap_to_wake), stringResource(R.string.label_tap_to_wake_desc), o, connected, link::setOption) } }
        }
    }
}

/** System: the watch's name, and from stage 3 the playback screen's auto-show. */
@Composable
fun WatchSystemScreen(onBack: () -> Unit) {
    val app = LocalContext.current.applicationContext as SecondOSApplication
    val link = app.link
    val record by link.record.collectAsState()
    var renaming by rememberSaveable { mutableStateOf(false) }
    val options by link.options.collectAsState()
    WatchOptionsPage(stringResource(R.string.header_system), onBack) { current, connected ->
        fun option(key: String) = current.firstOrNull { it.key == key }
        SettingsGroup {
            option(OptionKeys.MEDIA_AUTO_SHOW)?.takeIf { it.available }?.let { o ->
                row { shapes -> OptionRow(shapes, R.drawable.ic_music_note, stringResource(R.string.label_media_controls), stringResource(R.string.label_media_auto_desc), o, connected, link::setOption) }
            }
            option(OptionKeys.WATCH_NAME)?.let { o ->
                row { shapes ->
                    SegmentedListItem(
                        onClick = { renaming = true },
                        enabled = connected && o.writable,
                        shapes = shapes,
                        colors = settingsRowColors(),
                        leadingContent = { RowIcon(R.drawable.ic_badge) },
                        supportingContent = { Text(o.stringValue ?: record?.name.orEmpty()) },
                    ) {
                        Text(stringResource(R.string.label_watch_name))
                    }
                }
            }
        }
    }
    if (renaming) {
        // The family's name dialog (owner, 17 Dec 2026: the shared screens as the family's)
        NameDialog(
            title = stringResource(R.string.dialog_watch_name_title),
            fieldLabel = stringResource(R.string.label_name),
            initial = options.firstOrNull { it.key == OptionKeys.WATCH_NAME }?.stringValue ?: record?.name.orEmpty(),
            onDismiss = { renaming = false },
            maxLength = NAME_LIMIT,
            onConfirm = { link.setOption(OptionKeys.WATCH_NAME, stringValue = it); renaming = false },
        )
    }
}

/** Under the title while the watch is away: the watch's rows show its last values, disabled (SPEC §4.12.2). */
@Composable
private fun NotConnectedLine() {
    Row(Modifier.padding(start = 16.dp, end = 16.dp, bottom = 8.dp), verticalAlignment = Alignment.CenterVertically) {
        Icon(painterResource(R.drawable.ic_watch_off), contentDescription = null, tint = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.size(20.dp))
        Spacer(Modifier.width(8.dp))
        Text(stringResource(R.string.label_watch_not_connected), style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
    }
}

/** A switch of the watch's: disabled when the watch is away or the option isn't there yet ("Coming later"). */
@Composable
private fun OptionRow(
    shapes: ListItemShapes,
    @DrawableRes icon: Int,
    title: String,
    description: String?,
    option: OptionValue,
    connected: Boolean,
    set: (String, Boolean?, String?) -> Unit,
) {
    val checked = option.boolValue == true
    val supporting = if (!option.available) stringResource(R.string.value_later) else description
    SegmentedListItem(
        checked = checked,
        onCheckedChange = { set(option.key, it, null) },
        enabled = connected && option.available && option.writable,
        shapes = shapes,
        colors = settingsRowColors(),
        leadingContent = { RowIcon(icon) },
        trailingContent = { Switch(checked = checked, onCheckedChange = null, enabled = connected && option.available && option.writable) },
        supportingContent = supporting?.let { { Text(it) } },
    ) {
        Text(title, maxLines = 2)
    }
}
