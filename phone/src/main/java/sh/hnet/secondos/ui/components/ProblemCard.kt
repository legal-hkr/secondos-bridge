package sh.hnet.secondos.ui.components

import android.content.ActivityNotFoundException
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.provider.Settings
import androidx.annotation.DrawableRes
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import sh.hnet.secondos.SecondOSApplication
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.LifecycleResumeEffect
import sh.hnet.secondos.R
import sh.hnet.secondos.notifications.NotificationRelay
import sh.hnet.secondos.notifications.WatchListenerService

/** One problem, as the family's problem card (Clock's ProblemCard; SPEC §4.7.4): icon, title and sentence, the one fixing action. */
@Composable
fun ProblemCard(@DrawableRes icon: Int, title: String, text: String, button: String?, onClick: () -> Unit) {
    Surface(
        shape = RoundedCornerShape(20.dp),
        color = MaterialTheme.colorScheme.errorContainer,
        contentColor = MaterialTheme.colorScheme.onErrorContainer,
        modifier = Modifier.fillMaxWidth().semantics { liveRegion = LiveRegionMode.Assertive },
    ) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                Icon(painterResource(icon), contentDescription = null)
                Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    Text(title, style = MaterialTheme.typography.titleMedium)
                    Text(text, style = MaterialTheme.typography.bodyMedium)
                }
            }
            button?.let {
                Button(
                    onClick = onClick,
                    colors = ButtonDefaults.buttonColors(containerColor = MaterialTheme.colorScheme.error, contentColor = MaterialTheme.colorScheme.onError),
                    modifier = Modifier.align(Alignment.End),
                ) {
                    Text(it)
                }
            }
        }
    }
}

/** Whether the app holds notification access (SPEC §4.7.4), checked again each time the page comes back to the front. */
@Composable
fun rememberNotificationAccess(): Boolean {
    val context = LocalContext.current
    var access by remember { mutableStateOf(NotificationRelay.hasAccess(context)) }
    LifecycleResumeEffect(Unit) {
        access = NotificationRelay.hasAccess(context)
        onPauseOrDispose { }
    }
    return access
}

/**
 * "Brak dostępu do powiadomień" (SPEC §4.7.4), on the watch's page and above the list of apps (§4.9): its button
 * opens the system's notification access page for this app.
 */
@Composable
fun NotificationAccessCard() {
    val context = LocalContext.current
    ProblemCard(
        R.drawable.ic_notifications_off,
        stringResource(R.string.title_no_notification_access),
        stringResource(R.string.msg_no_notification_access),
        stringResource(R.string.button_open_settings),
    ) { openNotificationAccess(context) }
}

/**
 * "Brak dostępu do trybu „Nie przeszkadzać”" (SPEC §4.7.4), shown only while Do Not Disturb is shared with the watch:
 * its button opens the system's Do Not Disturb access page.
 */
@Composable
fun DndAccessCard() {
    val context = LocalContext.current
    ProblemCard(
        R.drawable.ic_do_not_disturb_off,
        stringResource(R.string.title_no_dnd_access),
        stringResource(R.string.msg_no_dnd_access),
        stringResource(R.string.button_open_settings),
    ) { openDndAccess(context) }
}

/** Whether the app holds Do Not Disturb access, checked again each time the page comes back to the front and when the system says it changed. */
@Composable
fun rememberDndAccess(): Boolean {
    val dnd = (LocalContext.current.applicationContext as SecondOSApplication).dnd
    LifecycleResumeEffect(Unit) {
        dnd.refreshAccess()
        onPauseOrDispose { }
    }
    val access by dnd.access.collectAsState()
    return access
}

/** The system's Do Not Disturb access page, its list of apps: Android has no public page for one app. */
fun openDndAccess(context: Context) {
    try {
        context.startActivity(Intent(Settings.ACTION_NOTIFICATION_POLICY_ACCESS_SETTINGS))
    } catch (_: ActivityNotFoundException) {
        // No such page on this system: nothing to open
    }
}

/** The system's notification access page of our listener; where the system has none, the list of every listener (SPEC §4.7.4). */
private fun openNotificationAccess(context: Context) {
    val listener = ComponentName(context, WatchListenerService::class.java)
    try {
        context.startActivity(
            Intent(Settings.ACTION_NOTIFICATION_LISTENER_DETAIL_SETTINGS).putExtra(Settings.EXTRA_NOTIFICATION_LISTENER_COMPONENT_NAME, listener.flattenToString()),
        )
    } catch (_: ActivityNotFoundException) {
        try {
            context.startActivity(Intent(Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS))
        } catch (_: ActivityNotFoundException) {
            // No such page on this system: nothing to open
        }
    }
}
