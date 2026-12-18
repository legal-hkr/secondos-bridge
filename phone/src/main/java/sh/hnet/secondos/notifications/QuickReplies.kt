package sh.hnet.secondos.notifications

import android.content.Context
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.stringPreferencesKey
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import sh.hnet.secondos.R
import sh.hnet.secondos.protocol.wire.NotificationLimits

/**
 * The user's ready replies for the watch, in their order (SPEC §4.10, D43): the five defaults, in the app's language,
 * when the list is first made or reset; from then on only what the user keeps. Kept beside the app choices; the relay
 * sends the whole list to the watch at every change.
 */
class QuickReplyStore(private val context: Context, private val scope: CoroutineScope) {
    /** Null until read. */
    val state: StateFlow<List<String>?> = context.notificationData.data
        .map { prefs -> prefs[REPLIES]?.let(QuickReplyRules::decode) }
        .stateIn(scope, SharingStarted.Eagerly, null)

    init {
        // The first run: the defaults become the list
        scope.launch { context.notificationData.edit { prefs -> if (REPLIES !in prefs) prefs[REPLIES] = QuickReplyRules.encode(defaults()) } }
    }

    /** Changes the list as it is when the write happens. */
    suspend fun update(change: (List<String>) -> List<String>) {
        context.notificationData.edit { prefs -> prefs[REPLIES] = QuickReplyRules.encode(change(prefs[REPLIES]?.let(QuickReplyRules::decode) ?: defaults())) }
    }

    suspend fun reset() = update { defaults() }

    private fun defaults(): List<String> = DEFAULTS.map(context::getString)

    private companion object {
        val REPLIES = stringPreferencesKey("replies")
        val DEFAULTS = listOf(R.string.reply_default_1, R.string.reply_default_2, R.string.reply_default_3, R.string.reply_default_4, R.string.reply_default_5)
    }
}

/** What a quick reply may be, and how the list is kept: one line each, in order. */
object QuickReplyRules {
    /** A reply is a button of up to two lines on the watch's round screen (SPEC §4.10). */
    const val MAX_LENGTH = 40

    /** As many as the watch takes. */
    const val MAX_COUNT = NotificationLimits.QUICK_REPLIES

    /** One line, without the spaces around it. */
    fun clean(text: String): String = text.replace('\n', ' ').replace('\r', ' ').trim()

    /** [text] is on [replies] already, other than at [except] (the one being edited): the same words whatever their case. */
    fun duplicate(replies: List<String>, text: String, except: Int? = null): Boolean =
        replies.withIndex().any { (index, reply) -> index != except && reply.equals(clean(text), ignoreCase = true) }

    fun encode(replies: List<String>): String = replies.map(::clean).filter { it.isNotEmpty() }.take(MAX_COUNT).joinToString("\n")

    fun decode(stored: String): List<String> = stored.split('\n').filter { it.isNotEmpty() }
}
