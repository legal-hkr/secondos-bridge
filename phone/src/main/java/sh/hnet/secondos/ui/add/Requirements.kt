@file:OptIn(ExperimentalMaterial3ExpressiveApi::class, ExperimentalMaterial3Api::class)

package sh.hnet.secondos.ui.add

import android.Manifest
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothManager
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.location.LocationManager
import android.provider.Settings
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.annotation.DrawableRes
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.material3.Button
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.ExperimentalMaterial3ExpressiveApi
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialShapes
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.toShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import androidx.lifecycle.compose.LifecycleResumeEffect
import sh.hnet.secondos.R
import sh.hnet.secondos.link.locationEnabled
import sh.hnet.secondos.link.unregisterQuietly
import sh.hnet.secondos.ui.components.TooltipIconButton

/** What adding a watch needs before a code is scanned or typed. */
private enum class Missing { BLUETOOTH, LOCATION }

private fun missing(context: Context): Missing? = when {
    context.getSystemService(BluetoothManager::class.java)?.adapter?.isEnabled != true -> Missing.BLUETOOTH
    !locationEnabled(context) -> Missing.LOCATION
    else -> null
}

/**
 * Bluetooth and location before the scanner and the code's page (owner, 17 Dec 2026: checked before a code is scanned
 * or typed, not after): while one is off, its page in their place, the one button turning it on; the page gives way
 * by itself once it is on (also from the quick settings, which don't pause the app). Pairing checks again at its start.
 */
@Composable
fun PairingRequirements(onBack: () -> Unit, content: @Composable () -> Unit) {
    val context = LocalContext.current
    var lacking by remember { mutableStateOf(missing(context)) }
    LifecycleResumeEffect(Unit) {
        lacking = missing(context)
        onPauseOrDispose { }
    }
    DisposableEffect(Unit) {
        val receiver = object : BroadcastReceiver() {
            override fun onReceive(context: Context, intent: Intent) {
                lacking = missing(context)
            }
        }
        val filter = IntentFilter(BluetoothAdapter.ACTION_STATE_CHANGED).apply { addAction(LocationManager.MODE_CHANGED_ACTION) }
        ContextCompat.registerReceiver(context, receiver, filter, ContextCompat.RECEIVER_NOT_EXPORTED)
        onDispose { context.unregisterQuietly(receiver) }
    }
    val settings = rememberLauncherForActivityResult(ActivityResultContracts.StartActivityForResult()) { lacking = missing(context) }
    when (lacking) {
        null -> content()
        Missing.BLUETOOTH -> ProblemPage(
            R.drawable.ic_bluetooth_disabled,
            stringResource(R.string.title_bluetooth_off),
            stringResource(R.string.msg_bluetooth_off_adding),
            stringResource(R.string.button_turn_on_bluetooth),
            onClick = {
                // Before the companion dialog the app may not ask to turn Bluetooth on itself: the system's page does
                val allowed = ContextCompat.checkSelfPermission(context, Manifest.permission.BLUETOOTH_CONNECT) == PackageManager.PERMISSION_GRANTED
                settings.launch(Intent(if (allowed) BluetoothAdapter.ACTION_REQUEST_ENABLE else Settings.ACTION_BLUETOOTH_SETTINGS))
            },
            navigation = { TooltipIconButton(R.drawable.ic_arrow_back, stringResource(R.string.content_description_back), onBack) },
        )
        Missing.LOCATION -> ProblemPage(
            R.drawable.ic_location_off,
            stringResource(R.string.title_location_off),
            stringResource(R.string.msg_location_off_adding),
            stringResource(R.string.button_turn_on_location),
            onClick = { settings.launch(Intent(Settings.ACTION_LOCATION_SOURCE_SETTINGS)) },
            navigation = { TooltipIconButton(R.drawable.ic_arrow_back, stringResource(R.string.content_description_back), onBack) },
        )
    }
}

/** A page with one problem (SPEC §4.6): the shape with the icon, what happened, why and what to do, one button. */
@Composable
internal fun ProblemPage(@DrawableRes icon: Int, title: String, text: String, button: String, onClick: () -> Unit, navigation: @Composable () -> Unit) {
    Surface(Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.surface) {
        Column(Modifier.fillMaxSize().windowInsetsPadding(WindowInsets.safeDrawing)) {
            TopAppBar(title = {}, navigationIcon = navigation)
            Column(Modifier.weight(1f).padding(start = 16.dp, end = 16.dp, top = 56.dp)) {
                Box(Modifier.size(88.dp).clip(MaterialShapes.Cookie9Sided.toShape()).background(MaterialTheme.colorScheme.errorContainer), contentAlignment = Alignment.Center) {
                    Icon(painterResource(icon), contentDescription = null, tint = MaterialTheme.colorScheme.onErrorContainer, modifier = Modifier.size(44.dp))
                }
                Spacer(Modifier.height(20.dp))
                Text(title, style = MaterialTheme.typography.headlineMedium)
                Text(text, style = MaterialTheme.typography.bodyLarge, color = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.padding(top = 8.dp))
            }
            Button(onClick = onClick, modifier = Modifier.fillMaxWidth().padding(16.dp).height(56.dp)) {
                Text(button)
            }
        }
    }
}
