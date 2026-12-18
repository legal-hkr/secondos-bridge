@file:OptIn(ExperimentalMaterial3ExpressiveApi::class, ExperimentalMaterial3Api::class)

package sh.hnet.secondos.ui.notifications

import android.text.format.DateUtils
import androidx.compose.foundation.Image
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.text.input.clearText
import androidx.compose.foundation.text.input.rememberTextFieldState
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.ExperimentalMaterial3ExpressiveApi
import androidx.compose.material3.Icon
import androidx.compose.material3.ListItemShapes
import androidx.compose.material3.SearchBarDefaults
import androidx.compose.material3.SegmentedListItem
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.rememberSearchBarState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.LifecycleResumeEffect
import java.text.Collator
import androidx.compose.ui.res.pluralStringResource
import sh.hnet.secondos.ui.components.SettingsGroup
import sh.hnet.secondos.ui.components.SettingsNavigationRow
import sh.hnet.secondos.ui.components.SettingsPage
import sh.hnet.secondos.R
import sh.hnet.secondos.SecondOSApplication
import sh.hnet.secondos.notifications.AppRow
import sh.hnet.secondos.notifications.AppSections
import sh.hnet.secondos.notifications.Choices
import sh.hnet.secondos.notifications.NotifyingApp
import sh.hnet.secondos.notifications.NotifyingApps
import sh.hnet.secondos.ui.components.EmptyState
import sh.hnet.secondos.ui.components.LazySettingsPage
import sh.hnet.secondos.ui.components.NotificationAccessCard
import sh.hnet.secondos.ui.components.SETTINGS_GROUP_GAP
import sh.hnet.secondos.ui.components.SETTINGS_ROW_GAP
import sh.hnet.secondos.ui.components.SettingsGroupHeader
import sh.hnet.secondos.ui.components.TooltipIconButton
import sh.hnet.secondos.ui.components.groupShapes
import sh.hnet.secondos.ui.components.SettingsSwitchRow
import sh.hnet.secondos.ui.components.openDndAccess
import sh.hnet.secondos.ui.components.rememberDndAccess
import sh.hnet.secondos.ui.components.rememberNotificationAccess
import sh.hnet.secondos.ui.components.settingsRowColors

/**
 * Notifications on the watch (SPEC §4.9, board 09): the problem card while the app has no notification access, Do Not
 * Disturb shared with the phone, and the way to the apps – on a page of their own (owner, 18 Dec 2026: the switch
 * above a search field and a long list looked wrong).
 */
@Composable
fun NotificationsScreen(onBack: () -> Unit, onOpenApps: () -> Unit) {
    val context = LocalContext.current
    val app = context.applicationContext as SecondOSApplication
    val choices by app.choices.state.collectAsState()
    val access = rememberNotificationAccess()
    val dndAccess = rememberDndAccess()
    SettingsPage(title = stringResource(R.string.title_notifications), onBack = onBack) {
        if (!access) NotificationAccessCard()
        SettingsGroup {
            row { shapes ->
                // The user's choice as it is: without the access the watch's page says what doesn't work, and turning the
                // switch on opens the system's page (SPEC §4.9; shown off without the access, it couldn't be turned off – review)
                SettingsSwitchRow(
                    shapes, R.drawable.ic_do_not_disturb_on, stringResource(R.string.label_dnd), choices?.dndTogether == true,
                    { on ->
                        app.choices.setDndTogether(on)
                        if (on && !dndAccess) openDndAccess(context)
                    },
                    supporting = stringResource(R.string.value_dnd_together),
                )
            }
            row { shapes ->
                val off = choices?.disabled?.size ?: 0
                SettingsNavigationRow(
                    shapes,
                    R.drawable.ic_apps,
                    stringResource(R.string.label_apps),
                    supporting = if (off == 0) stringResource(R.string.value_all_apps) else pluralStringResource(R.plurals.value_apps_off, off, off),
                    onClick = onOpenApps,
                )
            }
        }
    }
}

/**
 * The apps whose notifications go to the watch (SPEC §4.9): the family's search field (as Keyboard's learned words:
 * the input alone under the bar, filtering the list in place), then "Ostatnie" – the apps that posted in the last 7
 * days, newest first, with when – and "Wszystkie", the rest A–Z. Every app is on unless switched off; a switch is
 * saved at once and the relay reads the same choices, so there is nothing to send or save here.
 */
@Composable
fun NotificationAppsScreen(onBack: () -> Unit) {
    val context = LocalContext.current
    val app = context.applicationContext as SecondOSApplication
    val choices by app.choices.state.collectAsState()
    val locale = LocalConfiguration.current.locales[0]
    val collator = remember(locale) { Collator.getInstance(locale) }
    val source = remember { NotifyingApps(app) }
    // Read again each time the page comes back to the front: an app may have been installed or removed meanwhile
    var resumes by remember { mutableIntStateOf(0) }
    LifecycleResumeEffect(Unit) {
        resumes++
        onPauseOrDispose { }
    }
    val recentPackages = choices?.recent?.keys
    // Hundreds of labels from the system: off the main thread, once the choices are read; the last list stays while the next is read
    val apps by produceState<List<NotifyingApp>?>(null, recentPackages, resumes, locale) {
        // The switched-off ones as they are now: one switched off on this page is listed already
        if (resumes > 0 && recentPackages != null) value = source.load(recentPackages + choices?.disabled.orEmpty())
    }
    val recent = choices?.recent
    // "5 min ago" counts from the moment the times were last read
    val now = remember(recent, resumes) { System.currentTimeMillis() }
    val sections = remember(apps, recent, now, collator) {
        val loaded = apps ?: return@remember null
        AppSections.of(loaded, recent ?: return@remember null, now, collator)
    }

    val field = rememberTextFieldState()
    val query = field.text.toString()
    val found = remember(sections, query) { if (query.isBlank()) null else sections?.search(query) }
    val keyboard = LocalSoftwareKeyboardController.current
    val toggle = { packageName: String, enabled: Boolean -> app.choices.setEnabled(packageName, enabled) }

    Box(Modifier.fillMaxSize().imePadding()) {
        LazySettingsPage(title = stringResource(R.string.label_apps), onBack = onBack, state = rememberLazyListState()) {
            item(key = "search") {
                // The input alone under the bar, as Keyboard's learned words and Clock's city search: the field carries the bar's container itself
                SearchBarDefaults.InputField(
                    textFieldState = field,
                    searchBarState = rememberSearchBarState(),
                    onSearch = { keyboard?.hide() },
                    placeholder = { Text(stringResource(R.string.hint_search_apps), maxLines = 1, overflow = TextOverflow.Ellipsis) },
                    leadingIcon = { Icon(painterResource(R.drawable.ic_search), contentDescription = null) },
                    trailingIcon = if (field.text.isNotEmpty()) {
                        { TooltipIconButton(R.drawable.ic_close, stringResource(R.string.content_description_clear_search), { field.clearText() }) }
                    } else null,
                    colors = SearchBarDefaults.inputFieldColors(
                        focusedContainerColor = SearchBarDefaults.colors().containerColor,
                        unfocusedContainerColor = SearchBarDefaults.colors().containerColor,
                        disabledContainerColor = SearchBarDefaults.colors().containerColor,
                    ),
                    modifier = Modifier.fillMaxWidth().padding(bottom = SETTINGS_GROUP_GAP),
                )
            }
            val current = choices
            when {
                // The list is being read: nothing to show for a moment
                sections == null || current == null -> Unit
                if (found != null) found.isEmpty() else sections.isEmpty -> item(key = "empty") {
                    EmptyState(R.drawable.ic_apps, stringResource(R.string.label_no_apps), Modifier.padding(top = 48.dp))
                }
                // Search: the same rows in one group
                found != null -> appRows(found, current, now, source, toggle)
                else -> {
                    if (sections.recent.isNotEmpty()) {
                        item(key = "header recent") { SettingsGroupHeader(stringResource(R.string.header_recent)) }
                        appRows(sections.recent, current, now, source, toggle)
                    }
                    if (sections.all.isNotEmpty()) {
                        item(key = "header all") {
                            Box(Modifier.padding(top = if (sections.recent.isEmpty()) 0.dp else SETTINGS_GROUP_GAP)) { SettingsGroupHeader(stringResource(R.string.header_all)) }
                        }
                        appRows(sections.all, current, now, source, toggle)
                    }
                }
            }
        }
    }
}

/** One group's rows, laid out one by one in the lazy list: 2 dp apart, the group's corners by place. */
private fun LazyListScope.appRows(rows: List<AppRow>, choices: Choices, now: Long, source: NotifyingApps, onToggle: (String, Boolean) -> Unit) {
    itemsIndexed(rows, key = { _, row -> "app ${row.app.packageName}" }, contentType = { _, _ -> "app" }) { position, row ->
        Box(Modifier.animateItem().padding(bottom = if (position < rows.lastIndex) SETTINGS_ROW_GAP else 0.dp)) {
            AppSwitchRow(
                shapes = groupShapes(position, rows.size),
                source = source,
                app = row.app,
                // "5 min ago", "yesterday": the system's own wording
                supporting = row.lastPosted?.let { DateUtils.getRelativeTimeSpanString(it, now, DateUtils.MINUTE_IN_MILLIS, DateUtils.FORMAT_ABBREV_RELATIVE).toString() },
                checked = choices.enabled(row.app.packageName),
                onCheckedChange = { onToggle(row.app.packageName, it) },
            )
        }
    }
}

/** An app's row (SPEC §4.9), the family's switch row with the app's own icon in the leading slot: the whole row toggles. */
@Composable
private fun AppSwitchRow(shapes: ListItemShapes, source: NotifyingApps, app: NotifyingApp, supporting: String?, checked: Boolean, onCheckedChange: (Boolean) -> Unit) {
    SegmentedListItem(
        checked = checked,
        onCheckedChange = onCheckedChange,
        shapes = shapes,
        colors = settingsRowColors(),
        leadingContent = { AppIcon(source, app.packageName) },
        trailingContent = { Switch(checked = checked, onCheckedChange = null) },
        supportingContent = supporting?.let { { Text(it) } },
    ) {
        Text(app.label)
    }
}

/** The app's own icon, 40 dp (SPEC §4.9), read when its row first shows; the slot keeps its size meanwhile. */
@Composable
private fun AppIcon(source: NotifyingApps, packageName: String) {
    val size = with(LocalDensity.current) { 40.dp.roundToPx() }
    val icon by produceState(source.cachedIcon(packageName), packageName, size) { value = source.icon(packageName, size) }
    Box(Modifier.size(40.dp)) {
        icon?.let { Image(it, contentDescription = null, modifier = Modifier.fillMaxSize()) }
    }
}
