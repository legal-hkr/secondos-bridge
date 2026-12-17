@file:OptIn(ExperimentalMaterial3ExpressiveApi::class, ExperimentalMaterial3Api::class)

package sh.hnet.secondos.ui.add

import android.Manifest
import android.app.Activity
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothManager
import android.content.Intent
import android.content.pm.PackageManager
import android.provider.Settings
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.IntentSenderRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.annotation.DrawableRes
import androidx.annotation.StringRes
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.material3.ContainedLoadingIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.ExperimentalMaterial3ExpressiveApi
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import androidx.lifecycle.compose.LifecycleResumeEffect
import sh.hnet.secondos.Compatibility
import sh.hnet.secondos.R
import sh.hnet.secondos.SecondOSApplication
import sh.hnet.secondos.link.PairingFailure
import sh.hnet.secondos.link.PairingState
import sh.hnet.secondos.link.locationEnabled
import sh.hnet.secondos.ui.components.TooltipIconButton

/**
 * Adding the watch after the code (SPEC §4.4–§4.6): the system's companion dialog, then "Connecting…" with the
 * watch's name, then the watch's page; or one failure page in its place. Close cancels and leaves nothing behind.
 */
@Composable
fun ConnectScreen(onClose: () -> Unit, onDone: () -> Unit, onRetypeCode: () -> Unit, onScanAgain: () -> Unit, onLeave: () -> Unit) {
    val context = LocalContext.current
    val app = context.applicationContext as SecondOSApplication
    val state by app.pairing.state.collectAsState()
    val consent = rememberLauncherForActivityResult(ActivityResultContracts.StartIntentSenderForResult()) { result ->
        if (result.resultCode != Activity.RESULT_OK) app.pairing.consentDismissed()
    }
    BackHandler(onBack = onClose)
    LaunchedEffect(state) {
        when (val current = state) {
            is PairingState.Consent -> consent.launch(IntentSenderRequest.Builder(current.intentSender).build())
            is PairingState.WrongCode, PairingState.TooManyAttempts -> onRetypeCode()
            PairingState.Done -> onDone()
            // Restored after the process died: nothing is under way any more (review)
            PairingState.Idle -> onClose()
            else -> Unit
        }
    }
    when (val current = state) {
        is PairingState.Failed -> FailurePage(current, onClose = onClose, onRetypeCode = onRetypeCode, onScanAgain = onScanAgain, onLeave = onLeave)
        else -> ConnectingPage((current as? PairingState.Connecting)?.name, onClose)
    }
}

@Composable
private fun SmallBar(onClose: () -> Unit) {
    TopAppBar(
        title = {},
        navigationIcon = { TooltipIconButton(R.drawable.ic_close, stringResource(R.string.button_close), onClose) },
    )
}

/** "Connecting…": a few seconds of bonding, the key exchange and the first sync; no step list (SPEC §4.5). */
@Composable
private fun ConnectingPage(name: String?, onClose: () -> Unit) {
    Surface(Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.surface) {
        Column(Modifier.fillMaxSize().windowInsetsPadding(WindowInsets.safeDrawing)) {
            SmallBar(onClose)
            Column(Modifier.padding(start = 16.dp, end = 16.dp, top = 56.dp)) {
                ContainedLoadingIndicator(Modifier.size(88.dp))
                Spacer(Modifier.height(20.dp))
                name?.let { Text(it, style = MaterialTheme.typography.headlineMedium) }
                Text(stringResource(R.string.label_connecting), style = MaterialTheme.typography.bodyLarge, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
        }
    }
}

private class Failure(@param:DrawableRes val icon: Int, @param:StringRes val title: Int, @param:StringRes val button: Int)

private fun failureOf(failure: PairingFailure) = when (failure) {
    PairingFailure.NOT_FOUND -> Failure(R.drawable.ic_watch_off, R.string.title_watch_not_found, R.string.button_try_again)
    PairingFailure.BLUETOOTH_OFF -> Failure(R.drawable.ic_bluetooth_disabled, R.string.title_bluetooth_off, R.string.button_turn_on_bluetooth)
    PairingFailure.DECLINED -> Failure(R.drawable.ic_block, R.string.title_not_added, R.string.button_try_again)
    PairingFailure.CODE_EXPIRED -> Failure(R.drawable.ic_timer_off, R.string.title_code_expired, R.string.button_scan_again)
    PairingFailure.PAIRING_FAILED -> Failure(R.drawable.ic_link_off, R.string.title_not_connected, R.string.button_scan_again)
    PairingFailure.HAS_PHONE -> Failure(R.drawable.ic_phonelink_erase, R.string.title_watch_has_phone, R.string.button_scan_again)
    PairingFailure.UPDATE_APP -> Failure(R.drawable.ic_update, R.string.title_update_app, R.string.button_close)
    PairingFailure.UPDATE_WATCH -> Failure(R.drawable.ic_update, R.string.title_update_watch, R.string.button_close)
    PairingFailure.CONNECT_FAILED -> Failure(R.drawable.ic_link_off, R.string.title_not_connected, R.string.button_try_again)
    PairingFailure.LOCATION_OFF -> Failure(R.drawable.ic_location_off, R.string.title_location_off, R.string.button_turn_on_location)
}

/** One failure page in the connecting page's place (SPEC §4.6): what happened, why and what to do, one button. */
@Composable
private fun FailurePage(state: PairingState.Failed, onClose: () -> Unit, onRetypeCode: () -> Unit, onScanAgain: () -> Unit, onLeave: () -> Unit) {
    val context = LocalContext.current
    val app = context.applicationContext as SecondOSApplication
    val failure = failureOf(state.failure)
    val version = state.watchVersion ?: "?"
    val text = when (state.failure) {
        PairingFailure.NOT_FOUND -> stringResource(R.string.msg_watch_not_found)
        PairingFailure.BLUETOOTH_OFF -> stringResource(R.string.msg_bluetooth_off_adding)
        PairingFailure.DECLINED -> stringResource(R.string.msg_not_added)
        PairingFailure.CODE_EXPIRED -> stringResource(R.string.msg_code_expired)
        PairingFailure.PAIRING_FAILED -> stringResource(R.string.msg_pairing_failed)
        PairingFailure.HAS_PHONE -> stringResource(R.string.msg_watch_has_phone)
        PairingFailure.UPDATE_APP -> stringResource(R.string.msg_update_app, version, Compatibility.MAX_SECONDOS)
        PairingFailure.UPDATE_WATCH -> stringResource(R.string.msg_update_watch, version, Compatibility.MIN_SECONDOS)
        PairingFailure.CONNECT_FAILED -> stringResource(R.string.msg_connect_failed)
        PairingFailure.LOCATION_OFF -> stringResource(R.string.msg_location_off_adding)
    }
    val enable = rememberLauncherForActivityResult(ActivityResultContracts.StartActivityForResult()) { }
    // Back from turning Bluetooth or location on: try again with the same code
    LifecycleResumeEffect(state) {
        if (state.failure == PairingFailure.BLUETOOTH_OFF && context.getSystemService(BluetoothManager::class.java)?.adapter?.isEnabled == true) app.pairing.retry()
        if (state.failure == PairingFailure.LOCATION_OFF && locationEnabled(context)) app.pairing.retry()
        onPauseOrDispose { }
    }
    val action = {
        when (state.failure) {
            PairingFailure.NOT_FOUND, PairingFailure.DECLINED, PairingFailure.CONNECT_FAILED -> app.pairing.retry()
            PairingFailure.BLUETOOTH_OFF -> {
                // Before the companion dialog the app may not ask to turn Bluetooth on itself: the system's page does
                val allowed = ContextCompat.checkSelfPermission(context, Manifest.permission.BLUETOOTH_CONNECT) == PackageManager.PERMISSION_GRANTED
                enable.launch(Intent(if (allowed) BluetoothAdapter.ACTION_REQUEST_ENABLE else Settings.ACTION_BLUETOOTH_SETTINGS))
            }
            PairingFailure.CODE_EXPIRED, PairingFailure.PAIRING_FAILED, PairingFailure.HAS_PHONE -> if (state.typed) {
                app.pairing.cancel()
                onRetypeCode()
            } else {
                onScanAgain()
            }
            PairingFailure.UPDATE_APP, PairingFailure.UPDATE_WATCH -> onLeave()
            PairingFailure.LOCATION_OFF -> enable.launch(Intent(Settings.ACTION_LOCATION_SOURCE_SETTINGS))
        }
    }
    ProblemPage(
        failure.icon,
        stringResource(failure.title),
        text,
        stringResource(failure.button),
        onClick = action,
        navigation = { TooltipIconButton(R.drawable.ic_close, stringResource(R.string.button_close), onClose) },
    )
}
