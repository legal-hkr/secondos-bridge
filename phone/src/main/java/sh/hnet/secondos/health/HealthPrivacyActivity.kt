package sh.hnet.secondos.health

import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.ui.Modifier
import sh.hnet.secondos.ui.health.HealthPrivacyScreen
import sh.hnet.secondos.ui.theme.SecondOSTheme

/**
 * What the app does with health data, for Health Connect (SPEC §4.15): the system opens it from the link on its
 * permission screens, and an app without such a page is given no health permission at all. Only the system can
 * start it (the manifest's `START_VIEW_PERMISSION_USAGE`); the same page is in the app under "Dane o zdrowiu".
 */
class HealthPrivacyActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        enableEdgeToEdge()
        super.onCreate(savedInstanceState)
        setContent {
            SecondOSTheme {
                Surface(Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.surface) {
                    HealthPrivacyScreen(onBack = ::finish)
                }
            }
        }
    }
}
