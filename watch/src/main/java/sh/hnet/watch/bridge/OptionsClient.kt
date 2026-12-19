package sh.hnet.watch.bridge

import android.content.Context
import android.net.Uri
import android.os.Bundle
import android.util.Log
import androidx.core.net.toUri
import androidx.core.os.BundleCompat
import sh.hnet.secondos.protocol.wire.OptionValue
import sh.hnet.secondos.protocol.wire.SetOption

/**
 * The options of one of the watch's apps – Settings, the launcher – through its provider, behind the signature
 * permission `sh.hnet.watch.permission.OPTIONS` (LOGIKA-2 §8, LOGIKA-5). The app keeps its options and knows how
 * each is read and written; the bridge passes them to the phone and the phone's changes back, without knowing one
 * from another: a new option needs nothing here. The providers' contract, `call` only:
 *
 * - `get`: every option, a bundle each in `options` – `key`, and of `bool`, `number`, `string` the one it has;
 *   `numbers` or `strings` when only some values are taken; `writable` and `available` when false;
 * - `set`, the key as the argument: the value in the extras (`bool`, `number` or `string`);
 * - `watch`: what tells that an option changed – content addresses in `uris`, broadcasts in `actions`.
 */
class OptionsClient(private val context: Context, private val authority: String) {
    private val uri: Uri = "content://$authority/".toUri()

    /** What tells that an option of this app changed. */
    class Watched(val uris: List<Uri>, val actions: List<String>)

    /** Every option the app has, as the phone gets it; empty when the app can't be reached (an image without it). */
    fun get(): List<OptionValue> = try {
        val bundle = context.contentResolver.call(uri, "get", null, null)
        bundle?.let { BundleCompat.getParcelableArrayList(it, "options", Bundle::class.java) }.orEmpty().mapNotNull { option ->
            val key = option.getString("key")?.takeIf { it.length <= KEY_LIMIT } ?: return@mapNotNull null
            OptionValue(
                key = key,
                boolValue = if (option.containsKey("bool")) option.getBoolean("bool") else null,
                stringValue = option.getString("string")?.take(TEXT_LIMIT),
                available = option.getBoolean("available", true),
                writable = option.getBoolean("writable", true),
                numberValue = if (option.containsKey("number")) option.getLong("number") else null,
                numberChoices = option.getLongArray("numbers")?.take(CHOICES_LIMIT).orEmpty(),
                stringChoices = option.getStringArray("strings")?.take(CHOICES_LIMIT)?.map { it.take(TEXT_LIMIT) }.orEmpty(),
            )
        }
    } catch (e: Exception) {
        Log.w(TAG, "Options of $authority not available: ${e.javaClass.simpleName}")
        emptyList()
    }

    /** The phone's change, to the app: it takes what it can take and leaves the rest as it was. */
    fun set(option: SetOption) {
        val extras = Bundle().apply {
            option.boolValue?.let { putBoolean("bool", it) }
            option.numberValue?.let { putLong("number", it) }
            option.stringValue?.let { putString("string", it.take(TEXT_LIMIT)) }
        }
        try {
            context.contentResolver.call(uri, "set", option.key, extras)
        } catch (e: Exception) {
            Log.w(TAG, "Option of $authority not set: ${e.javaClass.simpleName}")
        }
    }

    /** What to follow; null when the app doesn't answer now. */
    fun watch(): Watched? = try {
        context.contentResolver.call(uri, "watch", null, null)?.let { bundle ->
            Watched(
                // Its own address too: an app whose options are its own data announces them there
                uris = listOf(uri) + BundleCompat.getParcelableArrayList(bundle, "uris", Uri::class.java).orEmpty(),
                actions = bundle.getStringArrayList("actions").orEmpty(),
            )
        }
    } catch (e: Exception) {
        Log.w(TAG, "Options of $authority not followed: ${e.javaClass.simpleName}")
        null
    }

    private companion object {
        const val TAG = "OptionsClient"

        /** What one option may carry: the options of a session fit a frame many times over. */
        const val KEY_LIMIT = 64
        const val TEXT_LIMIT = 200
        const val CHOICES_LIMIT = 64
    }
}
