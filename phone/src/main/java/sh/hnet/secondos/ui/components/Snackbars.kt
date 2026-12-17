package sh.hnet.secondos.ui.components

import androidx.compose.material3.SnackbarDuration
import androidx.compose.material3.SnackbarHostState
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch

/** One short message, replacing any shown (the family's standard duration). */
fun CoroutineScope.launchSnackbar(host: SnackbarHostState, text: String) {
    launch {
        host.currentSnackbarData?.dismiss()
        host.showSnackbar(text, duration = SnackbarDuration.Short)
    }
}
