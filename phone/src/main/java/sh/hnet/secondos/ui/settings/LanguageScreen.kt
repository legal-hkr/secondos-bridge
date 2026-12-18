@file:OptIn(ExperimentalMaterial3ExpressiveApi::class)

package sh.hnet.secondos.ui.settings

import android.app.LocaleManager
import android.content.Context
import android.os.LocaleList
import androidx.annotation.StringRes
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.material3.ExperimentalMaterial3ExpressiveApi
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import sh.hnet.secondos.R
import sh.hnet.secondos.ui.components.SettingsGroup
import sh.hnet.secondos.ui.components.SettingsPage
import sh.hnet.secondos.ui.components.SettingsRadioRow

/** A language the app is translated into; an empty tag follows the system. */
class AppLanguage(val tag: String, @param:StringRes val name: Int)

val appLanguages = listOf(
    AppLanguage("", R.string.language_system_default),
    AppLanguage("en", R.string.language_name_en),
    AppLanguage("pl", R.string.language_name_pl),
)

/** The app's language tag; empty when it follows the system. */
fun currentLanguageTag(context: Context): String {
    val locales = context.getSystemService(LocaleManager::class.java).applicationLocales
    return if (locales.isEmpty) "" else locales.get(0)?.language.orEmpty()
}

internal fun setLanguage(context: Context, tag: String) {
    context.getSystemService(LocaleManager::class.java).applicationLocales =
        if (tag.isEmpty()) LocaleList.getEmptyLocaleList() else LocaleList.forLanguageTags(tag)
}

/** Language (as ComfyChair): one choice among the translations; the system recreates the activity in it. */
@Composable
fun LanguageScreen(onBack: () -> Unit) {
    val context = LocalContext.current
    val current = remember { currentLanguageTag(context) }
    SettingsPage(title = stringResource(R.string.title_settings_language), onBack = onBack) {
        Column(Modifier.selectableGroup()) {
            SettingsGroup {
                appLanguages.forEach { language ->
                    row { shapes ->
                        SettingsRadioRow(shapes, stringResource(language.name), selected = language.tag == current, onSelect = {
                            if (language.tag != current) setLanguage(context, language.tag)
                        })
                    }
                }
            }
        }
    }
}
