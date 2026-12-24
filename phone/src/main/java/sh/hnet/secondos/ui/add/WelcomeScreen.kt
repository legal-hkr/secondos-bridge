package sh.hnet.secondos.ui.add

import android.content.Context
import android.content.pm.PackageManager
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import sh.hnet.secondos.R
import sh.hnet.secondos.ui.components.AppLogo
import sh.hnet.secondos.ui.components.FormPage

/** The phone has a camera; without one adding a watch goes straight to typing the code (SPEC §4.2). One that can't be used says so on the scanner's page. */
fun canScan(context: Context): Boolean = context.packageManager.hasSystemFeature(PackageManager.FEATURE_CAMERA_ANY)

/** The first run (SPEC §4.1): the logo, the name, one line, "Add watch". Every permission but the camera comes later. */
@Composable
fun WelcomeScreen(onAdd: () -> Unit, onAddByCode: () -> Unit) {
    val context = LocalContext.current
    val hasCamera = canScan(context)
    FormPage(title = null, confirmLabel = stringResource(R.string.button_add_watch), onConfirm = if (hasCamera) onAdd else onAddByCode) {
        Column(Modifier.padding(top = 48.dp)) {
            AppLogo(titleInset = 0.dp)
            Text(stringResource(R.string.app_name), style = MaterialTheme.typography.headlineLarge)
            Text(
                stringResource(R.string.desc_welcome),
                style = MaterialTheme.typography.bodyLarge,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(top = 8.dp),
            )
        }
    }
}
