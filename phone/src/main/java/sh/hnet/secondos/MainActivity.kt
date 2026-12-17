package sh.hnet.secondos

import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.runtime.getValue
import androidx.compose.runtime.produceState
import sh.hnet.secondos.about.WhatsNew
import sh.hnet.secondos.ui.SecondOSApp
import sh.hnet.secondos.ui.theme.SecondOSTheme

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        enableEdgeToEdge()
        super.onCreate(savedInstanceState)
        if (savedInstanceState == null) WhatsNew.recordStart(this)
        val app = application as SecondOSApplication
        setContent {
            SecondOSTheme {
                // Nothing is drawn until it is known whether a watch is added: no flash of the first run
                val hasWatch by produceState<Boolean?>(null) { value = app.store.current() != null }
                hasWatch?.let { SecondOSApp(startWithWatch = it) }
            }
        }
    }
}
