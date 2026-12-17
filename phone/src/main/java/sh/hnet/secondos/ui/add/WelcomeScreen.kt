package sh.hnet.secondos.ui.add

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

/** The first run (SPEC §4.1): the logo, the name, one line, "Add watch". Every permission but the camera comes later. */
@Composable
fun WelcomeScreen(onAdd: () -> Unit, onAddByCode: () -> Unit) {
    val context = LocalContext.current
    // A phone without a camera goes straight to typing the code (SPEC §4.2)
    val hasCamera = context.packageManager.hasSystemFeature(PackageManager.FEATURE_CAMERA_ANY)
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
