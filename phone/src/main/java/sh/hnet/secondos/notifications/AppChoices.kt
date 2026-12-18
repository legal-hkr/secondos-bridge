package sh.hnet.secondos.notifications

import android.content.Context
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.stringSetPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
import java.io.IOException
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch

internal val Context.notificationData: DataStore<Preferences> by preferencesDataStore("notifications")

/**
 * Which apps' notifications go to the watch (SPEC §4.9, D41): all of them unless switched off, a newly installed app
 * too. [recent]: when each app last posted a notification, for the page's "Ostatnie" – the package and the time only,
 * nothing of a notification's content, kept for [RECENT_MS]. [dndTogether]: "Nie przeszkadzać – Razem z telefonem"
 * (§4.9), on by default.
 */
data class Choices(val disabled: Set<String> = emptySet(), val recent: Map<String, Long> = emptyMap(), val dndTogether: Boolean = true) {
    fun enabled(packageName: String) = packageName !in disabled
}

class AppChoices(private val context: Context, private val scope: CoroutineScope) {
    /** Null until read: nothing is sent to the watch before the user's choices are known. */
    val state: StateFlow<Choices?> = context.notificationData.data
        .map { prefs ->
            Choices(
                disabled = prefs[DISABLED].orEmpty(),
                recent = prefs[RECENT].orEmpty().mapNotNull { entry ->
                    val time = entry.substringBefore('|').toLongOrNull() ?: return@mapNotNull null
                    entry.substringAfter('|') to time
                }.toMap(),
                dndTogether = prefs[DND_TOGETHER] ?: true,
            )
        }
        .stateIn(scope, SharingStarted.Eagerly, null)

    fun setEnabled(packageName: String, enabled: Boolean) {
        scope.launch {
            context.notificationData.edit { prefs ->
                val disabled = prefs[DISABLED].orEmpty()
                prefs[DISABLED] = if (enabled) disabled - packageName else disabled + packageName
            }
        }
    }

    /**
     * A backup restored, or the defaults ([disabled] empty, [dndTogether] on): replaces the choices and, unless null,
     * the quick [replies]; the recent apps stay, they aren't a choice. One write, finished even when the page that
     * asked goes away meanwhile (review: several writes could stop halfway). False when it couldn't be written.
     */
    suspend fun restore(disabled: Set<String>, dndTogether: Boolean, replies: List<String>?): Boolean = withContext(NonCancellable) {
        try {
            context.notificationData.edit { prefs ->
                prefs[DISABLED] = disabled
                prefs[DND_TOGETHER] = dndTogether
                if (replies != null) prefs[QuickReplyStore.REPLIES] = QuickReplyRules.encode(replies)
            }
            true
        } catch (e: IOException) {
            false
        }
    }

    fun setDndTogether(on: Boolean) {
        scope.launch { context.notificationData.edit { prefs -> prefs[DND_TOGETHER] = on } }
    }

    /** [packageName] posted a notification at [time]; written at most once a minute an app. */
    fun posted(packageName: String, time: Long) {
        val last = state.value?.recent?.get(packageName) ?: 0
        if (time - last < WRITE_INTERVAL_MS) return
        scope.launch {
            context.notificationData.edit { prefs ->
                val kept = prefs[RECENT].orEmpty().filter { entry ->
                    val then = entry.substringBefore('|').toLongOrNull() ?: return@filter false
                    entry.substringAfter('|') != packageName && time - then < RECENT_MS
                }
                prefs[RECENT] = kept.toSet() + "$time|$packageName"
            }
        }
    }

    companion object {
        private val DISABLED = stringSetPreferencesKey("disabled")
        private val RECENT = stringSetPreferencesKey("recent")
        private val DND_TOGETHER = booleanPreferencesKey("dnd_together")
        private const val WRITE_INTERVAL_MS = 60_000L

        /** "Ostatnie": the last 7 days (SPEC §4.9). */
        const val RECENT_MS = 7 * 24 * 60 * 60_000L
    }
}
