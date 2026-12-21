@file:OptIn(ExperimentalMaterial3ExpressiveApi::class)

package sh.hnet.secondos.ui.health

import android.content.ActivityNotFoundException
import android.content.Context
import android.text.format.DateFormat
import android.text.format.DateUtils
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.ExperimentalMaterial3ExpressiveApi
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.LifecycleResumeEffect
import kotlinx.coroutines.CoroutineScope
import sh.hnet.secondos.R
import sh.hnet.secondos.SecondOSApplication
import sh.hnet.secondos.health.HealthConnect
import sh.hnet.secondos.health.HealthForwarding
import sh.hnet.secondos.protocol.wire.HealthKinds
import sh.hnet.secondos.ui.components.SettingsGroup
import sh.hnet.secondos.ui.components.SettingsLinkRow
import sh.hnet.secondos.ui.components.SettingsNavigationRow
import sh.hnet.secondos.ui.components.SettingsPage
import sh.hnet.secondos.ui.components.SettingsSwitchRow
import sh.hnet.secondos.ui.components.launchSnackbar
import java.util.Date

/**
 * "Dane o zdrowiu" (SPEC §4.15, board 14, where it is "Zdrowie"; renamed by the owner, 20 Dec 2026): whether what the watch measured is written to Health Connect, and the two ways
 * out – Health Connect itself, where the app's permissions are, and what the app does with health data. The app is only the
 * way there (owner, 20 Dec 2026): it shows nothing of the data themselves; that is the phone's health app's.
 *
 * Turning it on asks on Health Connect's own screen, for writing only. Something given: on, for the kinds of data
 * that were permitted. Everything refused: it stays off, with a snackbar. Permissions that are missing while it is on
 * – taken away later, or never given – show as a problem, here and on the watch's page, not as "off".
 *
 * **The page asks by itself, once** (owner's D124), when it is opened while writing is on and a kind of data has
 * permissions that were never asked for: a kind that came with an update of the app – the steps go on meanwhile –,
 * or everything after a backup from another phone.
 */
@Composable
fun HealthScreen(onBack: () -> Unit, onOpenPrivacy: () -> Unit, snackbars: SnackbarHostState, messageScope: CoroutineScope) {
    val context = LocalContext.current
    val app = context.applicationContext as SecondOSApplication
    val forwarding by app.health.state.collectAsState()
    val refused = stringResource(R.string.msg_no_hc_permissions)
    val request = rememberLauncherForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { _ ->
        app.health.refresh()
        // What counts is what the app may write now, whichever of its permissions were asked for this time
        if (app.health.permitted()) app.health.setOn(true) else messageScope.launchSnackbar(snackbars, refused)
    }
    val toAsk = forwarding?.toAsk ?: 0
    LaunchedEffect(toAsk) {
        if (toAsk != 0) {
            app.health.setAsked(toAsk)
            request.launch(HealthConnect.permissions(toAsk))
        }
    }
    // Permissions are given and taken on Health Connect's own pages: looked at again whenever this one is back in front
    LifecycleResumeEffect(Unit) {
        app.health.refresh()
        onPauseOrDispose { }
    }
    SettingsPage(title = stringResource(R.string.title_health), onBack = onBack) {
        val state = forwarding
        SettingsGroup {
            row { shapes ->
                SettingsSwitchRow(
                    shapes,
                    R.drawable.ic_monitor_heart,
                    stringResource(R.string.label_health_connect),
                    checked = state?.wanted == true,
                    onCheckedChange = { on ->
                        if (on) {
                            app.health.setAsked(HealthKinds.ALL)
                            request.launch(HealthConnect.permissions())
                        } else {
                            app.health.setOn(false)
                        }
                    },
                    supporting = state?.let { writingLabel(context, it) },
                    // Without Health Connect there is nothing to turn on; turning off always works
                    enabled = state != null && (state.available || state.wanted),
                    error = state != null && (state.nothingPermitted || state.partlyPermitted),
                )
            }
        }
        // No title over these two: the design's "Health Connect" would repeat the switch's name right above it, now
        // that no rows of data stand between them (owner, 20 Dec 2026)
        SettingsGroup {
            row { shapes -> SettingsLinkRow(shapes, R.drawable.ic_admin_panel_settings, stringResource(R.string.label_permissions), onClick = { openHealthConnect(context) }) }
            row { shapes -> SettingsNavigationRow(shapes, R.drawable.ic_policy, stringResource(R.string.label_health_privacy), onClick = onOpenPrivacy) }
        }
    }
}

/**
 * "Dane o zdrowiu w SecondOS" (SPEC §4.15): what the app does with health data, in three paragraphs, and the way to
 * Health Connect, where its permissions are. Also what Health Connect opens from its own permission screens
 * ([sh.hnet.secondos.health.HealthPrivacyActivity]).
 */
@Composable
fun HealthPrivacyScreen(onBack: () -> Unit) {
    val context = LocalContext.current
    SettingsPage(title = stringResource(R.string.title_health_privacy), onBack = onBack) {
        Surface(shape = MaterialTheme.shapes.large, color = MaterialTheme.colorScheme.surfaceContainer, modifier = Modifier.fillMaxWidth()) {
            Column(verticalArrangement = Arrangement.spacedBy(9.dp), modifier = Modifier.padding(horizontal = 16.dp, vertical = 14.dp)) {
                for (paragraph in listOf(R.string.desc_health_privacy_1, R.string.desc_health_privacy_2, R.string.desc_health_privacy_3)) {
                    Text(stringResource(paragraph), style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
            }
        }
        SettingsGroup {
            row { shapes -> SettingsLinkRow(shapes, R.drawable.ic_admin_panel_settings, stringResource(R.string.label_hc_permissions), onClick = { openHealthConnect(context) }) }
        }
    }
}

/** The switch's second line: unavailable, off, on without the permissions or without some of them, on with nothing written yet, or when it last wrote. */
private fun writingLabel(context: Context, state: HealthForwarding): String = when {
    !state.available -> context.getString(R.string.value_hc_unavailable)
    !state.wanted -> context.getString(R.string.value_not_writing)
    state.nothingPermitted -> context.getString(R.string.value_no_permissions)
    state.partlyPermitted -> context.getString(R.string.value_some_permissions)
    state.lastWritten == 0L -> context.getString(R.string.value_writing_no_data)
    else -> context.getString(R.string.value_writing_last, written(context, state.lastWritten))
}

/** "dziś, 10:40", "wczoraj, 21:40", then the locale's short date – as the watch's page says when the watch was last seen. */
internal fun written(context: Context, time: Long): String {
    val clock = DateFormat.getTimeFormat(context).format(Date(time))
    return when {
        DateUtils.isToday(time) -> context.getString(R.string.value_today_at, clock)
        DateUtils.isToday(time + DateUtils.DAY_IN_MILLIS) -> context.getString(R.string.value_yesterday_at, clock)
        else -> DateUtils.formatDateTime(context, time, DateUtils.FORMAT_SHOW_DATE or DateUtils.FORMAT_NUMERIC_DATE)
    }
}

/** Health Connect, where the app's permissions are given and taken; nothing on a system without it. */
private fun openHealthConnect(context: Context) {
    try {
        context.startActivity(HealthConnect.settingsIntent())
    } catch (_: ActivityNotFoundException) {
    }
}
