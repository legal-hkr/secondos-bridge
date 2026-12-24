package sh.hnet.watch.bridge

import android.content.Context
import android.net.Uri
import android.os.Bundle
import android.util.Log
import androidx.core.net.toUri
import androidx.core.os.BundleCompat
import sh.hnet.secondos.protocol.wire.BlobAssembler
import sh.hnet.secondos.protocol.wire.BlobLimits
import sh.hnet.secondos.protocol.wire.OptionChoice
import sh.hnet.secondos.protocol.wire.OptionChoices
import sh.hnet.secondos.protocol.wire.OptionList
import sh.hnet.secondos.protocol.wire.OptionValue
import sh.hnet.secondos.protocol.wire.SetOption

/**
 * The options of one of the watch's apps – Settings, the launcher – through its provider, behind the signature
 * permission `sh.hnet.watch.permission.OPTIONS` (LOGIKA-2 §8, LOGIKA-5). The app keeps its options and knows how
 * each is read and written; the bridge passes them to the phone and the phone's changes back, without knowing one
 * from another: a new option needs nothing here. The providers' contract, `call` only:
 *
 * - `get`: every option, a bundle each in `options` – `key`, and of `bool`, `number`, `string` and `list` (several
 *   texts in an order) the one it has; `numbers` or `strings` when only some values are taken, or `choices` when they
 *   are many and have names and pictures (a bundle each: `value`, `label`, `icon` – a picture's hash –, `sign` when
 *   that is a shape in one color, `detail` – a second line); `writable` and `available` when false;
 * - `set`, the key as the argument: the value in the extras (`bool`, `number`, `string` or `list`);
 * - `picture`, a hash as the argument: the picture a choice named, as `bytes`;
 * - `watch`: what tells that an option changed – content addresses in `uris`, broadcasts in `actions`.
 *
 * A list of choices goes to the phone as a blob, named by its hash in the option ([OptionValue.choicesHash]): the
 * phone asks for it once, not with every state. The pictures the same way. Used on the bridge's options thread.
 */
class OptionsClient(private val context: Context, private val authority: String) {
    private val uri: Uri = "content://$authority/".toUri()

    /** What tells that an option of this app changed. */
    class Watched(val uris: List<Uri>, val actions: List<String>)

    /** The lists of choices of the options last read, and of the reading before (the phone may still ask for one), by hash. */
    private var choices = emptyMap<String, ByteArray>()
    private var choicesBefore = emptyMap<String, ByteArray>()

    /** The pictures those lists named, by hash: only these are asked of the app. */
    private var pictures = emptySet<String>()
    private var picturesBefore = emptySet<String>()

    /** Every option the app has, as the phone gets it; empty when the app can't be reached (an image without it). */
    fun get(): List<OptionValue> = try {
        val bundle = context.contentResolver.call(uri, "get", null, null)
        val lists = HashMap<String, ByteArray>()
        val named = HashSet<String>()
        bundle?.let { BundleCompat.getParcelableArrayList(it, "options", Bundle::class.java) }.orEmpty().mapNotNull { option ->
            val key = option.getString("key")?.takeIf { it.length <= KEY_LIMIT } ?: return@mapNotNull null
            val list = BundleCompat.getParcelableArrayList(option, "choices", Bundle::class.java)?.take(LIST_LIMIT)?.mapNotNull { choice ->
                val value = choice.getString("value") ?: return@mapNotNull null
                OptionChoice(
                    value = value.take(TEXT_LIMIT),
                    label = choice.getString("label").orEmpty().take(TEXT_LIMIT),
                    iconHash = choice.getString("icon")?.takeIf { HASH.matches(it) }?.also { named += it },
                    detail = choice.getString("detail").orEmpty().take(TEXT_LIMIT),
                    sign = choice.getBoolean("sign"),
                )
            }
            val listHash = list?.takeIf { it.isNotEmpty() }?.let { OptionChoices(it).encode() }?.let { bytes -> BlobAssembler.hash(bytes).also { lists[it] = bytes } }
            OptionValue(
                choicesHash = listHash,
                key = key,
                boolValue = if (option.containsKey("bool")) option.getBoolean("bool") else null,
                stringValue = option.getString("string")?.take(TEXT_LIMIT),
                available = option.getBoolean("available", true),
                writable = option.getBoolean("writable", true),
                numberValue = if (option.containsKey("number")) option.getLong("number") else null,
                numberChoices = option.getLongArray("numbers")?.take(CHOICES_LIMIT).orEmpty(),
                stringChoices = option.getStringArray("strings")?.take(CHOICES_LIMIT)?.map { it.take(TEXT_LIMIT) }.orEmpty(),
                listValue = option.getStringArrayList("list")?.let { list -> OptionList(list.take(CHOICES_LIMIT).map { it.take(TEXT_LIMIT) }) },
            )
        }.also {
            // Another set of lists than the last reading's: that one is kept a reading longer
            if (lists.keys != choices.keys) {
                choicesBefore = choices
                picturesBefore = pictures
            }
            choices = lists
            pictures = named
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
            option.listValue?.let { list -> putStringArrayList("list", ArrayList(list.values.take(CHOICES_LIMIT).map { it.take(TEXT_LIMIT) })) }
        }
        try {
            context.contentResolver.call(uri, "set", option.key, extras)
        } catch (e: Exception) {
            Log.w(TAG, "Option of $authority not set: ${e.javaClass.simpleName}")
        }
    }

    /**
     * What the phone asks for by [hash] – a list of choices of this app's options, or a picture one of them named;
     * null when this app has no such thing. A picture is what its name says or it isn't given.
     */
    fun blob(hash: String): ByteArray? {
        (choices[hash] ?: choicesBefore[hash])?.let { return it }
        // Not a picture of this app's: the app isn't asked (it may have to start for the answer)
        if (hash !in pictures && hash !in picturesBefore) return null
        return try {
            context.contentResolver.call(uri, "picture", hash, null)?.getByteArray("bytes")?.takeIf { it.size <= BlobLimits.MAX && BlobAssembler.hash(it) == hash }
        } catch (e: Exception) {
            Log.w(TAG, "Picture of $authority not read: ${e.javaClass.simpleName}")
            null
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

        /** A list that travels as a blob: the apps of a watch. */
        const val LIST_LIMIT = 500
        val HASH = Regex("[0-9a-f]{64}")
    }
}
