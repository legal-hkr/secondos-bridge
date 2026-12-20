package sh.hnet.secondos.ui.settings

import android.app.LocaleManager
import android.widget.Toast
import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.launch
import sh.hnet.secondos.R
import sh.hnet.secondos.SecondOSApplication
import sh.hnet.secondos.ui.components.ConfirmDestructiveDialog
import sh.hnet.secondos.ui.components.DestructiveButton
import sh.hnet.secondos.ui.components.SettingsDescription
import sh.hnet.secondos.ui.components.SettingsPage

/**
 * Reset, the family's page (News's, Music's): Restore defaults, confirmed (SPEC §4.12.6). Every app sends its
 * notifications again, Do Not Disturb is shared again, the quick replies are the five defaults and the language
 * follows the system; the watch and its own settings stay.
 */
@Composable
fun ResetScreen(onBack: () -> Unit) {
    val context = LocalContext.current
    val app = context.applicationContext as SecondOSApplication
    val scope = rememberCoroutineScope()
    var confirming by rememberSaveable { mutableStateOf(false) }
    val done = stringResource(R.string.msg_defaults_restored)
    val failed = stringResource(R.string.error_not_restored)
    SettingsPage(title = stringResource(R.string.title_settings_reset), onBack = onBack) {
        SettingsDescription(stringResource(R.string.desc_settings_reset))
        // A single destructive action: an outlined button in the error color (owner's decision, as in Music)
        DestructiveButton(stringResource(R.string.button_restore_defaults), R.drawable.ic_history, { confirming = true }, Modifier.padding(top = 8.dp))
    }
    if (confirming) {
        ConfirmDestructiveDialog(
            icon = R.drawable.ic_history,
            title = stringResource(R.string.title_confirm_restore_defaults),
            text = AnnotatedString(stringResource(R.string.msg_confirm_restore_defaults)),
            confirmLabel = stringResource(R.string.button_restore),
            onConfirm = {
                confirming = false
                scope.launch {
                    val ownLanguage = currentLanguageTag(context).isNotEmpty()
                    // The default replies in the language the app is about to have: the system's, which only the
                    // locale manager tells apart from the app's own (review)
                    val locales = if (ownLanguage) context.getSystemService(LocaleManager::class.java).systemLocales else null
                    // Writing to Health Connect is off by default; what was written stays there
                    if (!app.choices.restore(disabled = emptySet(), dndTogether = true, replies = app.replies.defaults(locales)) || !app.health.restore(false)) {
                        Toast.makeText(context, failed, Toast.LENGTH_SHORT).show()
                        return@launch
                    }
                    Toast.makeText(context, done, Toast.LENGTH_SHORT).show()
                    // Last: a language change recreates the activity
                    if (ownLanguage) setLanguage(context, "")
                }
            },
            onDismiss = { confirming = false },
        )
    }
}
