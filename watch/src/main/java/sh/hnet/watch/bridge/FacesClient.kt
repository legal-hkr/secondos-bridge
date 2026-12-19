package sh.hnet.watch.bridge

import android.content.Context
import android.net.Uri
import android.os.Bundle
import android.util.Log
import androidx.core.net.toUri
import androidx.core.os.BundleCompat
import sh.hnet.secondos.protocol.wire.BlobAssembler
import sh.hnet.secondos.protocol.wire.BlobLimits
import sh.hnet.secondos.protocol.wire.FaceLimits
import sh.hnet.secondos.protocol.wire.FacePhase
import sh.hnet.secondos.protocol.wire.FaceSchema
import sh.hnet.secondos.protocol.wire.FaceStyle
import sh.hnet.secondos.protocol.wire.FacesState
import sh.hnet.secondos.protocol.wire.KeptStyle
import sh.hnet.secondos.protocol.wire.KeptStyleSet
import sh.hnet.secondos.protocol.wire.KeptValue
import sh.hnet.secondos.protocol.wire.StyleKind
import sh.hnet.secondos.protocol.wire.StyleOption
import sh.hnet.secondos.protocol.wire.StyleSetting
import sh.hnet.secondos.protocol.wire.StyleValue
import sh.hnet.secondos.protocol.wire.WatchFace

/**
 * The watch's faces, kept by the launcher, through its provider behind the signature permission
 * `sh.hnet.watch.permission.FACES` (LOGIKA-5 §8): the bridge passes them to the phone and the phone's choices back.
 * The provider's contract, `call` only:
 *
 * - `get`: every face installed, a bundle each in `faces` – `id`, `name`, `picture` (its picture's hash), `visible`
 *   (in the watch's picker), `editable`, `failed` (it didn't start when last chosen), `system` (the system's own
 *   face) –, the id of the `current` face and its `phase` (`running`, `starting`, `failed`);
 * - `set`, a face's id as the argument: that face becomes the current one;
 * - `visible`, a face's id as the argument: shown in the picker or not (`visible` in the extras);
 * - `picture`, a hash as the argument: the picture, as `bytes`;
 * - `style`, a face's id as the argument: the running face's `settings` (a bundle each: `id`, `name`, `description`,
 *   `icon`, `kind` – `list`, `bool`, `long`, `double` –, `options` with `id`, `name`, `icon`, the range as
 *   `long_min`/`long_max` or `double_min`/`double_max`, `parent_setting` and `parent_option` for a setting that
 *   belongs to an option of another) and their `values` (`setting`, and `option`, `bool`, `long` or `double`);
 *   empty for a face that isn't running or has none;
 * - `set_style`, a face's id as the argument: the `values` of the extras to the running face;
 * - `preview`, a face's id as the argument: the running face drawn with the `values` of the extras, nothing
 *   applied – the picture's hash as `picture`;
 * - `kept_styles`: the styles the launcher keeps for its faces, a bundle each in `styles` – the face's `id` and its
 *   `values` (`setting`, and `value`: the bytes the face holds, in hexadecimal) –, of every face a person has
 *   changed, whichever is on the watch;
 * - `set_kept_style`, a face's id as the argument: the style kept for it becomes the `values` of the extras, written
 *   the same way; none of them: no style is kept for the face.
 *
 * A change is told on [uri]. Used on the bridge's options thread.
 */
class FacesClient(private val context: Context) {
    val uri: Uri = "content://$AUTHORITY/".toUri()

    /** The pictures the faces last read named, and those of the reading before (the phone may still ask for one): only these are asked of the launcher. */
    private var pictures = emptySet<String>()
    private var picturesBefore = emptySet<String>()

    /** The faces' settings last read, and those of the reading before, as the blobs the phone asks for by their hash. */
    private var schemas = emptyMap<String, ByteArray>()
    private var schemasBefore = emptyMap<String, ByteArray>()

    /** The styles the launcher keeps for its faces as last read, and as read before that: the blobs the phone asks for by their hash. */
    private var kept = emptyMap<String, ByteArray>()
    private var keptBefore = emptyMap<String, ByteArray>()

    /** The icons the settings last read named, and the pictures of options not applied drawn last: asked of the launcher as the faces' pictures are. */
    private var icons = emptySet<String>()
    private val previews = ArrayDeque<String>()

    /** The faces as the phone gets them; null when the launcher has nothing to say now (the watch not unlocked since it started). */
    fun get(): FacesState? = try {
        // An answer without the faces is no answer (review)
        context.contentResolver.call(uri, "get", null, null)?.takeIf { it.containsKey("faces") }?.let { bundle ->
            val named = HashSet<String>()
            val faces = BundleCompat.getParcelableArrayList(bundle, "faces", Bundle::class.java).orEmpty().asSequence()
                .mapNotNull { face ->
                    val id = face.getString("id")?.takeIf { it.isNotEmpty() && it.length <= FaceLimits.TEXT } ?: return@mapNotNull null
                    WatchFace(
                        id = id,
                        name = face.getString("name").orEmpty().take(FaceLimits.TEXT),
                        pictureHash = face.getString("picture")?.takeIf { HASH.matches(it) },
                        visible = face.getBoolean("visible", true),
                        editable = face.getBoolean("editable", false),
                        failed = face.getBoolean("failed", false),
                        system = face.getBoolean("system", false),
                    )
                }
                .distinctBy { it.id }
                .take(FaceLimits.FACES)
                .toList()
            faces.mapNotNullTo(named) { it.pictureHash }
            if (named != pictures) {
                picturesBefore = pictures
                pictures = named
            }
            val phase = when (bundle.getString("phase")) {
                "running" -> FacePhase.RUNNING
                "starting" -> FacePhase.STARTING
                "failed" -> FacePhase.FAILED
                else -> FacePhase.UNKNOWN
            }
            // The current face is one of the faces, or none is (it is gone, and the watch draws its own in its place)
            FacesState(faces, current = bundle.getString("current")?.takeIf { current -> faces.any { it.id == current } }.orEmpty(), phase = phase.code)
        }
    } catch (e: Exception) {
        Log.w(TAG, "Faces not read: ${e.javaClass.simpleName}")
        null
    }

    /** The phone's choice of the current face, to the launcher: it takes a face it has. */
    fun set(id: String) = call("set", id, null)

    fun setVisible(id: String, visible: Boolean) = call("visible", id, Bundle().apply { putBoolean("visible", visible) })

    /** The faces last read, or those before them, named a picture by this [hash]. */
    fun names(hash: String) = hash in pictures || hash in picturesBefore

    /**
     * What the phone asks for by its [hash]: a face's settings, the styles kept for the faces, or a picture the launcher named – a face's, an
     * option's icon, an option not applied – and has now; a picture is what its name says or it isn't given.
     */
    fun blob(hash: String): ByteArray? {
        (schemas[hash] ?: schemasBefore[hash] ?: kept[hash] ?: keptBefore[hash])?.let { return it }
        if (!names(hash) && hash !in icons && hash !in previews) return null
        return try {
            context.contentResolver.call(uri, "picture", hash, null)?.getByteArray("bytes")?.takeIf { it.size <= BlobLimits.MAX && BlobAssembler.hash(it) == hash }
        } catch (e: Exception) {
            Log.w(TAG, "Face picture not read: ${e.javaClass.simpleName}")
            null
        }
    }

    /**
     * The settings of the face [id] and their values as the phone gets them: a face that runs and has any names them
     * by a blob's hash; any other has none. Null when the launcher doesn't answer.
     */
    fun style(id: String): FaceStyle? {
        if (id.isEmpty() || id.length > FaceLimits.TEXT) return null
        return try {
            context.contentResolver.call(uri, "style", id, null)?.let { bundle ->
                // A face that isn't running, or hasn't said its settings yet: none to name. One that said it has none a
                // person can change names an empty list – the phone can tell the two apart (review)
                if (!bundle.containsKey("settings")) return@let FaceStyle(id)
                val named = HashSet<String>()
                fun hash(from: Bundle) = from.getString("icon")?.takeIf { HASH.matches(it) }?.also { named += it }
                val settings = BundleCompat.getParcelableArrayList(bundle, "settings", Bundle::class.java).orEmpty().asSequence()
                    .mapNotNull { setting ->
                        val kind = when (setting.getString("kind")) {
                            "list" -> StyleKind.LIST
                            "bool" -> StyleKind.BOOLEAN
                            "long" -> StyleKind.LONG_RANGE
                            "double" -> StyleKind.DOUBLE_RANGE
                            else -> return@mapNotNull null
                        }
                        StyleSetting(
                            id = setting.getString("id")?.takeIf(::text) ?: return@mapNotNull null,
                            name = setting.getString("name").orEmpty().take(FaceLimits.TEXT),
                            description = setting.getString("description").orEmpty().take(FaceLimits.TEXT),
                            iconHash = hash(setting),
                            kind = kind.code,
                            options = BundleCompat.getParcelableArrayList(setting, "options", Bundle::class.java).orEmpty().asSequence()
                                .mapNotNull { option ->
                                    StyleOption(option.getString("id")?.takeIf(::text) ?: return@mapNotNull null, option.getString("name").orEmpty().take(FaceLimits.TEXT), hash(option))
                                }
                                .take(FaceLimits.OPTIONS)
                                .toList(),
                            longMin = setting.getLong("long_min"),
                            longMax = setting.getLong("long_max"),
                            doubleMin = setting.getDouble("double_min"),
                            doubleMax = setting.getDouble("double_max"),
                            parentSetting = setting.getString("parent_setting")?.takeIf(::text),
                            parentOption = setting.getString("parent_option")?.takeIf(::text),
                        )
                    }
                    .take(FaceLimits.SETTINGS)
                    .toList()
                val schema = FaceSchema(settings).encode()
                // More than a blob holds: no face's settings come near it
                if (schema.size > BlobLimits.MAX) return@let FaceStyle(id)
                val schemaHash = BlobAssembler.hash(schema)
                if (schemaHash !in schemas) {
                    schemasBefore = schemas
                    schemas = mapOf(schemaHash to schema)
                }
                icons = named
                val values = BundleCompat.getParcelableArrayList(bundle, "values", Bundle::class.java).orEmpty().asSequence()
                    .mapNotNull { value ->
                        StyleValue(
                            setting = value.getString("setting")?.takeIf(::text) ?: return@mapNotNull null,
                            option = value.getString("option")?.takeIf(::text),
                            bool = if (value.containsKey("bool")) value.getBoolean("bool") else null,
                            long = if (value.containsKey("long")) value.getLong("long") else null,
                            double = if (value.containsKey("double")) value.getDouble("double") else null,
                        )
                    }
                    // Of the settings told, whichever way the launcher lists the values
                    .filter { value -> settings.any { it.id == value.setting } }
                    .distinctBy { it.setting }
                    .toList()
                FaceStyle(id, schemaHash, values)
            }
        } catch (e: Exception) {
            Log.w(TAG, "Face settings not read: ${e.javaClass.simpleName}")
            null
        }
    }

    /** The phone's change of the running face's settings, to the launcher: the face takes what it can take. */
    fun setStyle(id: String, values: List<StyleValue>) = call("set_style", id, Bundle().apply { putParcelableArrayList("values", bundles(values)) })

    /** The running face drawn with [values] in place of its own, nothing applied: the picture's hash, or null when it couldn't be drawn. */
    fun preview(id: String, values: List<StyleValue>): String? {
        if (id.isEmpty() || id.length > FaceLimits.TEXT) return null
        return try {
            context.contentResolver.call(uri, "preview", id, Bundle().apply { putParcelableArrayList("values", bundles(values)) })
                ?.getString("picture")?.takeIf { HASH.matches(it) }
                ?.also { hash ->
                    previews.remove(hash)
                    previews.addLast(hash)
                    while (previews.size > PREVIEWS) previews.removeFirst()
                }
        } catch (e: Exception) {
            Log.w(TAG, "Face not drawn: ${e.javaClass.simpleName}")
            null
        }
    }

    /**
     * The styles the launcher keeps for its faces as the phone gets them, for a backup of the watch: the hash of the
     * blob that holds them all. Null when the launcher doesn't answer – and when the link can't carry every one of
     * them whole: a backup then says nothing of styles, rather than less than there is (restored, it would take away
     * what it didn't hold).
     */
    fun keptStyles(): String? = try {
        context.contentResolver.call(uri, "kept_styles", null, null)?.takeIf { it.containsKey("styles") }?.let { bundle ->
            val styles = BundleCompat.getParcelableArrayList(bundle, "styles", Bundle::class.java).orEmpty().map { style ->
                KeptStyle(
                    id = style.getString("id").orEmpty(),
                    values = BundleCompat.getParcelableArrayList(style, "values", Bundle::class.java).orEmpty().map { KeptValue(it.getString("setting").orEmpty(), it.getString("value").orEmpty()) },
                )
            }
            val set = if (styles.size > FaceLimits.FACES || styles.distinctBy { it.id }.size != styles.size || styles.any { !it.carried }) null else KeptStyleSet(styles).encode()
            if (set == null || set.size > BlobLimits.MAX) {
                // How many, never which
                Log.w(TAG, "Kept styles not told: more than the link carries (${styles.size})")
                return@let null
            }
            BlobAssembler.hash(set).also { hash ->
                if (hash !in kept) {
                    keptBefore = kept
                    kept = mapOf(hash to set)
                }
            }
        }
    } catch (e: Exception) {
        Log.w(TAG, "Kept styles not read: ${e.javaClass.simpleName}")
        null
    }

    /** The phone's style for a face, as a backup has it, to the launcher: kept whole, and only one the link carries whole. */
    fun setKeptStyle(id: String, values: List<KeptValue>) {
        if (!KeptStyle(id, values).carried) return
        call(
            "set_kept_style",
            id,
            Bundle().apply {
                putParcelableArrayList(
                    "values",
                    ArrayList(
                        values.map { value ->
                            Bundle().apply {
                                putString("setting", value.setting)
                                putString("value", value.value)
                            }
                        },
                    ),
                )
            },
        )
    }

    private fun bundles(values: List<StyleValue>) = ArrayList(
        values.asSequence().filter { text(it.setting) }.take(FaceLimits.SETTINGS).map { value ->
            Bundle().apply {
                putString("setting", value.setting)
                value.option?.takeIf(::text)?.let { putString("option", it) }
                value.bool?.let { putBoolean("bool", it) }
                value.long?.let { putLong("long", it) }
                value.double?.let { putDouble("double", it) }
            }
        }.toList(),
    )

    private fun text(value: String) = value.isNotEmpty() && value.length <= FaceLimits.TEXT

    private fun call(method: String, id: String, extras: Bundle?) {
        // No face has such an id: not cut to one that another face may have (review)
        if (id.isEmpty() || id.length > FaceLimits.TEXT) return
        try {
            context.contentResolver.call(uri, method, id, extras)
        } catch (e: Exception) {
            Log.w(TAG, "Faces: $method not done: ${e.javaClass.simpleName}")
        }
    }

    private companion object {
        const val TAG = "FacesClient"
        const val AUTHORITY = "sh.hnet.watch.launcher.faces"
        val HASH = Regex("[0-9a-f]{64}")

        /** As many pictures of options not applied as the launcher keeps. */
        const val PREVIEWS = 24
    }
}
