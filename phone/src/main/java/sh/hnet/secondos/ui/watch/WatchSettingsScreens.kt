package sh.hnet.secondos.ui.watch

import sh.hnet.secondos.ui.components.groupShapes
import sh.hnet.secondos.ui.components.SETTINGS_ROW_GAP
import sh.hnet.secondos.ui.components.LazySettingsPage
import sh.hnet.secondos.protocol.wire.OptionChoices
import sh.hnet.secondos.protocol.wire.OptionChoice
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.runtime.remember
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.material3.RadioButton
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.Image
import android.graphics.BitmapFactory
import android.icu.text.MeasureFormat
import android.icu.util.Measure
import android.icu.util.MeasureUnit
import android.os.SystemClock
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
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.CoroutineScope
import sh.hnet.secondos.R
import sh.hnet.secondos.SecondOSApplication
import sh.hnet.secondos.backup.WatchBackup
import sh.hnet.secondos.link.LinkState
import sh.hnet.secondos.link.OptionsReport
import sh.hnet.secondos.protocol.wire.OptionKeys
import sh.hnet.secondos.protocol.wire.OptionValue
import sh.hnet.secondos.ui.WatchPage
import sh.hnet.secondos.ui.components.NameDialog
import sh.hnet.secondos.ui.components.RowIcon
import sh.hnet.secondos.ui.components.SettingsGroup
import sh.hnet.secondos.ui.components.SettingsGroupScope
import sh.hnet.secondos.ui.components.SettingsNavigationRow
import sh.hnet.secondos.ui.components.SettingsPage
import sh.hnet.secondos.ui.components.SettingsSliderRow
import sh.hnet.secondos.ui.components.SingleChoiceDialog
import sh.hnet.secondos.ui.components.settingsRowColors
import sh.hnet.secondos.ui.settings.WatchBackupScreen
import java.text.NumberFormat
import java.util.Locale
import kotlin.math.roundToInt
import kotlin.math.roundToLong

/** The longest watch name the watch keeps (SPEC §4.12.2). */
private const val NAME_LIMIT = WatchBackup.MAX_NAME

/** The watch's options as the page has them: what the watch last said, and whether it is there to be told. */
private class WatchOptions(val all: List<OptionValue>, val report: OptionsReport, val connected: Boolean, val set: (key: String, bool: Boolean?, string: String?, number: Long?) -> Unit) {
    operator fun get(key: String): OptionValue? = all.firstOrNull { it.key == key }
    fun has(vararg keys: String): Boolean = keys.any { key -> all.any { it.key == key } }

    /** An option can be changed now: the watch is connected, has it, and lets the phone set it. */
    fun canSet(option: OptionValue): Boolean = connected && option.available && option.writable
}

/**
 * A page of the watch's settings (LOGIKA-5; SPEC §4.12.2): the values the watch last reported, changes sent at once
 * and kept on the watch. Without the watch the rows show its last values, disabled, under a line that says so. A
 * row is there only when the watch offers its option: an older watch has fewer.
 */
@Composable
private fun WatchOptionsPage(title: String, onBack: () -> Unit, content: @Composable ColumnScope.(WatchOptions) -> Unit) {
    val app = LocalContext.current.applicationContext as SecondOSApplication
    val state by app.link.state.collectAsState()
    val options by app.link.options.collectAsState()
    val report by app.link.optionsReport.collectAsState()
    val connected = state == LinkState.Connected
    SettingsPage(title = title, onBack = onBack, pinned = if (connected) null else { { NotConnectedLine() } }) {
        content(WatchOptions(options, report, connected, app.link::setOption))
    }
}

/**
 * The watch's settings (owner, 19 Dec 2026): its own Settings' list, in its order, with the pages that have something
 * the phone can change. Wi-Fi, Bluetooth, apps, security and the keyboard stay on the watch.
 */
@Composable
fun WatchSettingsScreen(onBack: () -> Unit, onOpen: (WatchPage) -> Unit) {
    WatchOptionsPage(stringResource(R.string.title_settings), onBack) { options ->
        SettingsGroup {
            fun page(page: WatchPage, @DrawableRes icon: Int, title: Int, vararg keys: String) {
                if (options.has(*keys)) row { shapes -> SettingsNavigationRow(shapes, icon, stringResource(title), onClick = { onOpen(page) }) }
            }
            page(WatchPage.PHONE, R.drawable.ic_mobile, R.string.watch_phone, OptionKeys.FROM_PHONE_NOTIFICATIONS, OptionKeys.FROM_PHONE_MEDIA, OptionKeys.FROM_PHONE_TIME, OptionKeys.FROM_PHONE_HEALTH)
            page(WatchPage.DISPLAY, R.drawable.ic_brightness_medium, R.string.label_watch_display, OptionKeys.BRIGHTNESS, OptionKeys.BRIGHTNESS_AUTO, OptionKeys.TIMEOUT, OptionKeys.FONT_SIZE, OptionKeys.ALWAYS_ON)
            page(WatchPage.VIBRATION, R.drawable.ic_mobile_vibrate, R.string.watch_vibration, OptionKeys.VIBRATION_NOTIFICATIONS, OptionKeys.VIBRATION_TOUCH)
            page(WatchPage.BATTERY, R.drawable.ic_battery_full, R.string.watch_battery, OptionKeys.BATTERY_SAVER, OptionKeys.BATTERY_SAVER_AUTO, OptionKeys.BATTERY_SAVER_OFF_CHARGED)
            // One switch: in the list itself, as the watch's airplane mode is in its own
            switch(options, OptionKeys.LOCATION, R.drawable.ic_location_on, R.string.watch_location)
            page(WatchPage.HOME, R.drawable.ic_watch, R.string.watch_home, OptionKeys.TILES, OptionKeys.BUTTON_TOP, OptionKeys.BUTTON_BOTTOM, OptionKeys.WRIST_RAISE, OptionKeys.TAP_TO_WAKE, OptionKeys.MEDIA_AUTO_SHOW)
            page(WatchPage.SYSTEM, R.drawable.ic_settings, R.string.header_system, OptionKeys.LANGUAGE, OptionKeys.TIME_FORMAT)
            page(WatchPage.ABOUT, R.drawable.ic_info, R.string.watch_about, OptionKeys.WATCH_NAME, OptionKeys.ABOUT_MODEL, OptionKeys.ABOUT_SECONDOS)
        }
        // Not one of the watch's own pages: the backup of these settings, kept by the phone for this watch (owner, 19 Dec 2026)
        SettingsGroup {
            row { shapes -> SettingsNavigationRow(shapes, R.drawable.ic_settings_backup_restore, stringResource(R.string.title_backup), onClick = { onOpen(WatchPage.BACKUP) }) }
        }
    }
}

@Composable
fun WatchSettingsPageScreen(page: WatchPage, onBack: () -> Unit, onOpenChoice: (String) -> Unit, onOpenTiles: () -> Unit, snackbars: SnackbarHostState, messageScope: CoroutineScope) {
    when (page) {
        WatchPage.PHONE -> WatchOptionsPage(stringResource(R.string.watch_phone), onBack) { options ->
            SettingsGroup {
                switch(options, OptionKeys.FROM_PHONE_NOTIFICATIONS, R.drawable.ic_notifications, R.string.watch_phone_notifications)
                switch(options, OptionKeys.FROM_PHONE_MEDIA, R.drawable.ic_music_note, R.string.watch_phone_media)
                switch(options, OptionKeys.FROM_PHONE_TIME, R.drawable.ic_schedule, R.string.watch_phone_time)
                switch(options, OptionKeys.FROM_PHONE_HEALTH, R.drawable.ic_favorite, R.string.watch_phone_health)
            }
        }
        WatchPage.DISPLAY -> WatchOptionsPage(stringResource(R.string.label_watch_display), onBack) { options ->
            // First on the page, above the brightness, as on the watch (owner)
            SettingsGroup {
                switch(options, OptionKeys.ALWAYS_ON, R.drawable.ic_visibility, R.string.label_always_on)
            }
            SettingsGroup(stringResource(R.string.watch_brightness)) {
                switch(options, OptionKeys.BRIGHTNESS_AUTO, R.drawable.ic_brightness_auto, R.string.watch_brightness_auto)
                // A slider needs steps between its ends; it moves over the watch's steps by their place, whatever their numbers.
                // With automatic brightness the watch only tells its level (not writable): the slider is off
                options[OptionKeys.BRIGHTNESS]?.takeIf { it.numberChoices.size > 2 }?.let { option ->
                    row { shapes ->
                        val steps = option.numberChoices
                        val locale = LocalConfiguration.current.locales[0]
                        fun place(position: Float) = position.roundToInt().coerceIn(steps.indices)
                        SettingsSliderRow(
                            shapes = shapes,
                            title = stringResource(R.string.watch_brightness_level),
                            saved = steps.indexOf(option.numberValue).coerceAtLeast(0).toFloat(),
                            range = 0f..steps.lastIndex.toFloat(),
                            steps = steps.size - 2,
                            valueText = { brightnessText(place(it), steps.size, locale) },
                            onChange = { options.set(option.key, null, null, steps[place(it)]) },
                            enabled = options.canSet(option),
                            // Back to the watch's level with every report: a change the watch didn't take, or never got
                            version = options.report.number,
                        )
                    }
                }
            }
            SettingsGroup {
                choice(options, OptionKeys.TIMEOUT, R.drawable.ic_timer, R.string.watch_timeout) { timeoutText(it) }
                choice(options, OptionKeys.FONT_SIZE, R.drawable.ic_format_size, R.string.watch_font_size) { fontSizeText(it) }
            }
        }
        WatchPage.VIBRATION -> WatchOptionsPage(stringResource(R.string.watch_vibration), onBack) { options ->
            SettingsGroup {
                strength(options, OptionKeys.VIBRATION_NOTIFICATIONS, R.drawable.ic_notifications, R.string.watch_vibration_notifications)
                strength(options, OptionKeys.VIBRATION_TOUCH, R.drawable.ic_touch_app, R.string.watch_vibration_touch)
            }
        }
        WatchPage.BATTERY -> WatchOptionsPage(stringResource(R.string.watch_battery), onBack) { options ->
            SettingsGroup {
                switch(options, OptionKeys.BATTERY_SAVER, R.drawable.ic_energy_savings_leaf, R.string.watch_battery_saver)
                choice(options, OptionKeys.BATTERY_SAVER_AUTO, R.drawable.ic_battery_1_bar, R.string.watch_battery_saver_auto) { level ->
                    if (level <= 0) stringResource(R.string.value_never) else stringResource(R.string.value_at_percent, level.toInt())
                }
                switch(options, OptionKeys.BATTERY_SAVER_OFF_CHARGED, R.drawable.ic_battery_charging_full, R.string.watch_battery_saver_off_charged)
            }
        }
        WatchPage.HOME -> WatchOptionsPage(stringResource(R.string.watch_home), onBack) { options ->
            // A shape of its own: what opens is a page of the home's content, not one setting (tiles SPEC §6.1)
            options[OptionKeys.TILES]?.listValue?.let { visible ->
                SettingsGroup {
                    row { shapes ->
                        val count = visible.values.size
                        SettingsNavigationRow(shapes, R.drawable.ic_view_carousel, stringResource(R.string.title_tiles), if (count == 0) stringResource(R.string.value_none) else stringResource(R.string.label_visible_count, count), onClick = onOpenTiles)
                    }
                }
            }
            SettingsGroup {
                appChoice(options, OptionKeys.BUTTON_TOP, R.string.watch_button_top, onOpenChoice)
                appChoice(options, OptionKeys.BUTTON_BOTTOM, R.string.watch_button_bottom, onOpenChoice)
            }
            SettingsGroup {
                switch(options, OptionKeys.WRIST_RAISE, R.drawable.ic_screen_rotation_up, R.string.label_wrist_raise, R.string.label_wrist_raise_desc)
                switch(options, OptionKeys.TAP_TO_WAKE, R.drawable.ic_touch_app, R.string.label_tap_to_wake, R.string.label_tap_to_wake_desc)
                switch(options, OptionKeys.MEDIA_AUTO_SHOW, R.drawable.ic_music_note, R.string.label_media_controls, R.string.label_media_auto_desc)
            }
        }
        WatchPage.SYSTEM -> WatchOptionsPage(stringResource(R.string.header_system), onBack) { options ->
            SettingsGroup {
                textChoice(options, OptionKeys.LANGUAGE, R.drawable.ic_translate, R.string.watch_language) { languageName(it) }
                textChoice(options, OptionKeys.TIME_FORMAT, R.drawable.ic_schedule, R.string.watch_time_format) { timeFormatText(it) }
            }
        }
        WatchPage.ABOUT -> AboutPage(onBack)
        WatchPage.BACKUP -> WatchBackupScreen(onBack, snackbars, messageScope)
    }
}

/** The title of the page that chooses for [key]. */
private fun choiceTitle(key: String): Int = when (key) {
    OptionKeys.BUTTON_TOP -> R.string.watch_button_top
    OptionKeys.BUTTON_BOTTOM -> R.string.watch_button_bottom
    else -> R.string.title_settings
}

/**
 * One of an option's many choices – a button's app (LOGIKA-5): the watch's own list, "none" first and then its apps
 * in its order with their icons, as the watch's screen for the same choice. A tap chooses and goes back, as there.
 * The list and the icons come from the watch when asked ([watchBlob]); without the watch the last list stays, not
 * to be chosen from.
 */
@Composable
fun WatchChoiceScreen(key: String, onBack: () -> Unit) {
    val app = LocalContext.current.applicationContext as SecondOSApplication
    val state by app.link.state.collectAsState()
    val options by app.link.options.collectAsState()
    val connected = state == LinkState.Connected
    val option = options.firstOrNull { it.key == key }
    val choices = watchChoices(option)
    val enabled = connected && option != null && option.available && option.writable
    // One choice a visit: the page leaves with it, and a tap while it leaves chooses nothing more (review)
    var chosen by remember { mutableStateOf(false) }
    LazySettingsPage(
        title = stringResource(choiceTitle(key)),
        onBack = onBack,
        state = rememberLazyListState(),
        pinned = if (connected) null else { { NotConnectedLine() } },
    ) {
        itemsIndexed(choices.orEmpty(), key = { _, choice -> "choice ${choice.value}" }, contentType = { _, _ -> "choice" }) { position, choice ->
            val rows = choices.orEmpty().size
            Box(Modifier.animateItem().padding(bottom = if (position < rows - 1) SETTINGS_ROW_GAP else 0.dp)) {
                val selected = choice.value == option?.stringValue
                SegmentedListItem(
                    selected = selected,
                    onClick = {
                        if (!chosen) {
                            chosen = true
                            if (!selected) app.link.setOption(key, stringValue = choice.value)
                            onBack()
                        }
                    },
                    enabled = enabled,
                    shapes = groupShapes(position, rows),
                    colors = settingsRowColors(),
                    leadingContent = { RadioButton(selected = selected, onClick = null, enabled = enabled) },
                    trailingContent = choice.iconHash?.let { hash -> { WatchPicture(hash) } },
                ) {
                    Text(choiceName(choice), maxLines = 2)
                }
            }
        }
    }
}

/** A choice's name: the watch's; the phone's own for the choice of nothing, and the value itself for an app without a name. */
@Composable
internal fun choiceName(choice: OptionChoice): String = when {
    choice.value.isEmpty() -> stringResource(R.string.value_none)
    choice.label.isEmpty() -> choice.value
    else -> choice.label
}

/** Informacje: the watch's name, to change, and what the watch tells of itself – as its own About (owner, D81). */
@Composable
private fun AboutPage(onBack: () -> Unit) {
    val app = LocalContext.current.applicationContext as SecondOSApplication
    val record by app.link.record.collectAsState()
    val reported by app.link.options.collectAsState()
    val time by app.link.timeStatus.collectAsState()
    var renaming by rememberSaveable { mutableStateOf(false) }
    val name = reported.firstOrNull { it.key == OptionKeys.WATCH_NAME }?.stringValue ?: record?.name.orEmpty()
    val locale = LocalConfiguration.current.locales[0]
    WatchOptionsPage(stringResource(R.string.watch_about), onBack) { options ->
        SettingsGroup {
            options[OptionKeys.WATCH_NAME]?.let { option ->
                row { shapes ->
                    SegmentedListItem(
                        onClick = { renaming = true },
                        enabled = options.canSet(option),
                        shapes = shapes,
                        colors = settingsRowColors(),
                        leadingContent = { RowIcon(R.drawable.ic_badge) },
                        supportingContent = { Text(name) },
                    ) {
                        Text(stringResource(R.string.label_watch_name))
                    }
                }
            }
        }
        SettingsGroup {
            fun told(key: String, @DrawableRes icon: Int, title: Int, value: @Composable (OptionValue) -> String = { it.stringValue.orEmpty() }) {
                options[key]?.let { option -> row { shapes -> InfoRow(shapes, icon, stringResource(title), value(option)) } }
            }
            told(OptionKeys.ABOUT_MODEL, R.drawable.ic_watch, R.string.watch_about_model)
            told(OptionKeys.ABOUT_SECONDOS, R.drawable.ic_deployed_code, R.string.watch_about_secondos)
            told(OptionKeys.ABOUT_ANDROID, R.drawable.ic_android, R.string.watch_about_android) { android ->
                // With its security patch, as the watch writes them together
                options[OptionKeys.ABOUT_SECURITY_PATCH]?.stringValue?.let { stringResource(R.string.watch_about_android_value, android.stringValue.orEmpty(), it) } ?: android.stringValue.orEmpty()
            }
            told(OptionKeys.ABOUT_BUILD, R.drawable.ic_code, R.string.watch_about_build)
            told(OptionKeys.ABOUT_SERIAL, R.drawable.ic_tag, R.string.watch_about_serial)
            told(OptionKeys.ABOUT_WIFI_MAC, R.drawable.ic_wifi, R.string.watch_about_wifi_mac)
            told(OptionKeys.ABOUT_BT_ADDRESS, R.drawable.ic_bluetooth, R.string.watch_about_bt_address)
            // The zone the watch keeps and whether it follows the phone: here, not on the watch's main page (owner, 20 Dec 2026)
            row { shapes -> InfoRow(shapes, R.drawable.ic_schedule, stringResource(R.string.label_time_zone_sync), timeLabel(time)) }
            // As the watch said it, and the time since it did; not without the watch – it may not be running at all
            if (options.connected) told(OptionKeys.ABOUT_UPTIME, R.drawable.ic_history, R.string.watch_about_uptime) {
                uptimeText((it.numberValue ?: 0) + SystemClock.elapsedRealtime() - options.report.at, locale)
            }
            told(OptionKeys.ABOUT_STORAGE, R.drawable.ic_storage, R.string.watch_about_storage) {
                stringResource(R.string.value_gigabytes, NumberFormat.getIntegerInstance(locale).format(((it.numberValue ?: 0) / 1e9).roundToLong()))
            }
        }
    }
    if (renaming) {
        // The family's name dialog (owner, 17 Dec 2026: the shared screens as the family's)
        NameDialog(
            title = stringResource(R.string.dialog_watch_name_title),
            fieldLabel = stringResource(R.string.label_name),
            initial = name,
            onDismiss = { renaming = false },
            maxLength = NAME_LIMIT,
            onConfirm = { app.link.setOption(OptionKeys.WATCH_NAME, stringValue = it); renaming = false },
        )
    }
}

// ---- Rows ----

/** A switch of the watch's, if the watch has it: disabled when the watch is away or the option isn't there yet ("Wkrótce"). */
private fun SettingsGroupScope.switch(options: WatchOptions, key: String, @DrawableRes icon: Int, title: Int, description: Int? = null) {
    val option = options[key] ?: return
    row { shapes ->
        val checked = option.boolValue == true
        val enabled = options.canSet(option)
        val supporting = if (!option.available) stringResource(R.string.value_later) else description?.let { stringResource(it) }
        SegmentedListItem(
            checked = checked,
            onCheckedChange = { options.set(key, it, null, null) },
            enabled = enabled,
            shapes = shapes,
            colors = settingsRowColors(),
            leadingContent = { RowIcon(icon) },
            trailingContent = { Switch(checked = checked, onCheckedChange = null, enabled = enabled) },
            supportingContent = supporting?.let { { Text(it) } },
        ) {
            Text(stringResource(title), maxLines = 2)
        }
    }
}

/**
 * One of many choices with names and pictures – a button's app: the row shows the one chosen, with its icon, and
 * opens the page that lists them ([WatchChoiceScreen]). Until the watch's list is here the row has no value to show.
 */
private fun SettingsGroupScope.appChoice(options: WatchOptions, key: String, title: Int, onOpen: (String) -> Unit) {
    val option = options[key] ?: return
    row { shapes ->
        val choices = watchChoices(option)
        val chosen = choices?.firstOrNull { it.value == option.stringValue }
        val icon = chosen?.iconHash
        SegmentedListItem(
            onClick = { onOpen(key) },
            // Nothing to choose from until the watch's list is here
            enabled = options.canSet(option) && choices != null,
            shapes = shapes,
            colors = settingsRowColors(),
            leadingContent = { if (icon != null) WatchPicture(icon) { RowIcon(R.drawable.ic_apps) } else RowIcon(R.drawable.ic_apps) },
            trailingContent = { Icon(painterResource(R.drawable.ic_chevron_right), contentDescription = null) },
            supportingContent = chosen?.let { { Text(choiceName(it)) } },
        ) {
            Text(stringResource(title), maxLines = 2)
        }
    }
}

/**
 * What the watch has under [hash] – a list of choices, a picture: asked of the connected watch when it isn't here,
 * null until it comes.
 */
@Composable
internal fun watchBlob(hash: String?): ByteArray? {
    val app = LocalContext.current.applicationContext as SecondOSApplication
    val arrivals by app.link.blobs.arrivals.collectAsState()
    val state by app.link.state.collectAsState()
    val bytes = remember(hash, arrivals) { hash?.let(app.link.blobs::get) }
    // Asked for again when it is gone from memory, too: the ones used last are kept
    LaunchedEffect(hash, state, bytes == null) {
        if (hash != null && bytes == null && state == LinkState.Connected) app.link.blobs.want(hash)
    }
    return bytes
}

/**
 * The choices behind [option]'s [OptionValue.choicesHash], when the watch's list is here; the list before it stays
 * while a changed one is on its way. A list is whatever the watch sent: no more of it than a watch has apps, each
 * value once (a row is known by it), names no longer than a row shows.
 */
@Composable
internal fun watchChoices(option: OptionValue?): List<OptionChoice>? {
    val bytes = watchBlob(option?.choicesHash)
    val decoded = remember(bytes) {
        bytes?.let(OptionChoices::decode)?.choices?.asSequence()
            ?.filter { it.value.length <= MAX_CHOICE_TEXT }
            ?.map { if (it.label.length > MAX_CHOICE_TEXT || it.detail.length > MAX_CHOICE_TEXT) it.copy(label = it.label.take(MAX_CHOICE_TEXT), detail = it.detail.take(MAX_CHOICE_TEXT)) else it }
            ?.distinctBy { it.value }
            ?.take(MAX_CHOICES)
            ?.toList()
    }
    var last by remember(option?.key) { mutableStateOf<List<OptionChoice>?>(null) }
    if (decoded != null) last = decoded
    return decoded ?: last
}

private const val MAX_CHOICES = 500
private const val MAX_CHOICE_TEXT = 200

/** A picture of the watch's by its hash – an app's icon –, as the family's lists show an app's icon; [placeholder] (nothing) until it comes. */
@Composable
private fun WatchPicture(hash: String, placeholder: @Composable () -> Unit = {}) {
    val image = watchImage(hash)
    Box(Modifier.size(40.dp)) {
        if (image != null) Image(image, contentDescription = null, modifier = Modifier.fillMaxSize()) else placeholder()
    }
}

/** The picture the watch has under [hash]; null until it comes, or for one that isn't one. */
@Composable
internal fun watchImage(hash: String?): ImageBitmap? {
    val bytes = watchBlob(hash)
    return remember(bytes) {
        bytes?.let { data ->
            // A picture as small as the watch sends them, or none: the bytes are whatever came
            val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            BitmapFactory.decodeByteArray(data, 0, data.size, bounds)
            if (bounds.outWidth in 1..MAX_PICTURE_PX && bounds.outHeight in 1..MAX_PICTURE_PX) BitmapFactory.decodeByteArray(data, 0, data.size)?.asImageBitmap() else null
        }
    }
}

/** The largest picture of the watch's the app draws: an app icon is 96 px. */
private const val MAX_PICTURE_PX = 512

/** One of the numbers the watch offers, each written by [label]: the row shows the one chosen and opens the family's choice dialog. */
private fun SettingsGroupScope.choice(options: WatchOptions, key: String, @DrawableRes icon: Int, title: Int, label: @Composable (Long) -> String) {
    val option = options[key] ?: return
    row { shapes ->
        // By its option, not its place: a row that comes or goes above doesn't hand its open dialog over (review)
        key(key) {
            var choosing by rememberSaveable { mutableStateOf(false) }
            val current = option.numberValue
            ChoiceRow(shapes, icon, stringResource(title), current?.let { label(it) }, options.canSet(option) && option.numberChoices.isNotEmpty()) { choosing = true }
            if (choosing) {
                SingleChoiceDialog(
                    title = AnnotatedString(stringResource(title)),
                    // A value set elsewhere that the watch doesn't offer stays the one chosen, not silently the first
                    options = if (current == null || current in option.numberChoices) option.numberChoices else option.numberChoices + current,
                    initial = current ?: option.numberChoices.first(),
                    label = label,
                    confirmLabel = stringResource(R.string.button_save),
                    onConfirm = { if (it != current) options.set(key, null, null, it); choosing = false },
                    onDismiss = { choosing = false },
                )
            }
        }
    }
}

/** As [choice], of the texts the watch offers (a language's tag). */
private fun SettingsGroupScope.textChoice(options: WatchOptions, key: String, @DrawableRes icon: Int, title: Int, label: @Composable (String) -> String) {
    val option = options[key] ?: return
    row { shapes ->
        key(key) {
            var choosing by rememberSaveable { mutableStateOf(false) }
            val current = option.stringValue
            ChoiceRow(shapes, icon, stringResource(title), current?.let { label(it) }, options.canSet(option) && option.stringChoices.isNotEmpty()) { choosing = true }
            if (choosing) {
                SingleChoiceDialog(
                    title = AnnotatedString(stringResource(title)),
                    options = if (current == null || current in option.stringChoices) option.stringChoices else option.stringChoices + current,
                    initial = current ?: option.stringChoices.first(),
                    label = label,
                    confirmLabel = stringResource(R.string.button_save),
                    onConfirm = { if (it != current) options.set(key, null, it, null); choosing = false },
                    onDismiss = { choosing = false },
                )
            }
        }
    }
}

/**
 * A vibration's strength: the watch's four, to choose from; a watch whose motor is only on or off offers two, and
 * the row is a switch, as on the watch.
 */
private fun SettingsGroupScope.strength(options: WatchOptions, key: String, @DrawableRes icon: Int, title: Int) {
    val option = options[key] ?: return
    if (option.numberChoices.size != 2) {
        choice(options, key, icon, title) { strengthText(it) }
        return
    }
    row { shapes ->
        val off = option.numberChoices.min()
        val checked = option.numberValue != off
        val enabled = options.canSet(option)
        SegmentedListItem(
            checked = checked,
            onCheckedChange = { on -> options.set(key, null, null, if (on) option.numberChoices.max() else off) },
            enabled = enabled,
            shapes = shapes,
            colors = settingsRowColors(),
            leadingContent = { RowIcon(icon) },
            trailingContent = { Switch(checked = checked, onCheckedChange = null, enabled = enabled) },
        ) {
            Text(stringResource(title), maxLines = 2)
        }
    }
}

@Composable
private fun ChoiceRow(shapes: ListItemShapes, @DrawableRes icon: Int, title: String, value: String?, enabled: Boolean, onClick: () -> Unit) {
    SegmentedListItem(
        onClick = onClick,
        enabled = enabled,
        shapes = shapes,
        colors = settingsRowColors(),
        leadingContent = { RowIcon(icon) },
        supportingContent = value?.let { { Text(it) } },
    ) {
        Text(title, maxLines = 2)
    }
}

/** Under the title while the watch is away: the watch's rows show its last values, disabled (SPEC §4.12.2). */
@Composable
internal fun NotConnectedLine() {
    Row(Modifier.padding(start = 16.dp, end = 16.dp, bottom = 8.dp), verticalAlignment = Alignment.CenterVertically) {
        Icon(painterResource(R.drawable.ic_watch_off), contentDescription = null, tint = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.size(20.dp))
        Spacer(Modifier.width(8.dp))
        Text(stringResource(R.string.label_watch_not_connected), style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
    }
}

// ---- Values as the watch writes them ----

/** A brightness step by its [place] among [count]: the share of the full ("60%"). */
private fun brightnessText(place: Int, count: Int, locale: Locale): String = NumberFormat.getPercentInstance(locale).format((place + 1) / count.toDouble())

/** "15 s", "1 min". */
@Composable
private fun timeoutText(ms: Long): String =
    if (ms >= 60_000) stringResource(R.string.value_minutes, (ms / 60_000).toInt()) else stringResource(R.string.value_seconds, (ms / 1000).toInt())

/** The watch's font sizes by their step; one the app doesn't know by its number. */
@Composable
private fun fontSizeText(step: Long): String = FONT_SIZES.getOrNull(step.toInt())?.let { stringResource(it) } ?: (step + 1).toString()

private val FONT_SIZES = listOf(R.string.watch_font_small, R.string.watch_font_default, R.string.watch_font_medium, R.string.watch_font_large, R.string.watch_font_larger, R.string.watch_font_largest)

@Composable
private fun strengthText(strength: Long): String = stringResource(
    when (strength) {
        0L -> R.string.watch_vibration_off
        1L -> R.string.watch_vibration_low
        3L -> R.string.watch_vibration_high
        else -> R.string.watch_vibration_medium
    },
)

/** A language in itself, with a capital: "English", "Polski" – as the watch lists them. */
@Composable
private fun languageName(tag: String): String {
    val locale = Locale.forLanguageTag(tag)
    return locale.getDisplayLanguage(locale).replaceFirstChar { it.titlecase(locale) }.ifEmpty { tag }
}

@Composable
private fun timeFormatText(value: String): String = stringResource(
    when (value) {
        "24" -> R.string.watch_time_format_24
        "12" -> R.string.watch_time_format_12
        else -> R.string.watch_time_format_auto
    },
)

/** "3 dni, 4 godz.", "4 godz.", "12 min": Android's own short measures in the app's language. */
private fun uptimeText(millis: Long, locale: Locale): String {
    val minutes = (millis.coerceAtLeast(0) / 60_000).toDouble().roundToInt()
    val days = minutes / (60 * 24)
    val hours = (minutes / 60) % 24
    val format = MeasureFormat.getInstance(locale, MeasureFormat.FormatWidth.SHORT)
    return when {
        days > 0 -> format.formatMeasures(Measure(days, MeasureUnit.DAY), Measure(hours, MeasureUnit.HOUR))
        hours > 0 -> format.formatMeasures(Measure(hours, MeasureUnit.HOUR))
        else -> format.formatMeasures(Measure(minutes, MeasureUnit.MINUTE))
    }
}
