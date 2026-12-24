package sh.hnet.secondos.link

import sh.hnet.secondos.protocol.wire.BlobAssembler
import sh.hnet.secondos.protocol.wire.FaceLimits
import sh.hnet.secondos.protocol.wire.FaceSchema
import sh.hnet.secondos.protocol.wire.FaceStyle
import sh.hnet.secondos.protocol.wire.KeptStyleSet
import sh.hnet.secondos.protocol.wire.StyleKind
import sh.hnet.secondos.protocol.wire.StyleSetting
import sh.hnet.secondos.protocol.wire.StyleValue

/**
 * The settings of the face the phone follows, as the watch last sent them (LOGIKA-5 §10) – kept on the watch, never
 * stored here –, and whether that was in the session that is up now.
 */
data class WatchFaceStyle(val style: FaceStyle, val fresh: Boolean)

/**
 * The styles the watch keeps for its faces, as it last named them: the blob to ask for ([hash]; null when the watch
 * can't say them), how many of this session's [sh.hnet.secondos.protocol.wire.SetKeptStyle] it has taken, and the
 * token of the asking it last heard. Kept on the watch; here only for the moment a backup is made or restored.
 */
data class WatchKeptStyles(val hash: String?, val answered: Int, val token: Int)

/**
 * The kept styles as the watch sent them, when they are what they may be: each face once, no more faces than a watch
 * has, each style one the link carries whole. Null otherwise – all of them or none: a backup that held some would,
 * restored, take the others away (review).
 */
internal fun KeptStyleSet.checked(): KeptStyleSet? = takeIf { styles.size <= FaceLimits.FACES && styles.all { it.carried } && styles.distinctBy { it.id }.size == styles.size }


private fun text(value: String) = value.isNotEmpty() && value.length <= FaceLimits.TEXT

/** A face's values as the watch sent them, held to what they may be: each setting once, no more than a face has, ids as the link carries them. */
internal fun FaceStyle.checked(): FaceStyle = copy(
    schemaHash = schemaHash?.takeIf { hash -> BlobAssembler.isHash(hash) },
    values = values.asSequence()
        .filter { text(it.setting) && (it.option == null || text(it.option!!)) && (it.double == null || it.double!!.isFinite()) }
        .distinctBy { it.setting }
        .take(FaceLimits.SETTINGS)
        .toList(),
    answered = answered.coerceAtLeast(0),
)

/**
 * A face's settings as the watch sent them, held to what settings may be: kinds the phone knows, each once in its
 * place (a setting may hang under several options of another), names no longer than a row shows, one of a list with
 * something to choose from, a range that is one.
 */
internal fun FaceSchema.checked(): FaceSchema = FaceSchema(
    settings.asSequence()
        .filter { text(it.id) && it.styleKind != StyleKind.UNKNOWN }
        .map { setting ->
            val parented = setting.parentSetting?.let(::text) == true && setting.parentOption?.let(::text) == true
            setting.copy(
                name = setting.name.take(FaceLimits.TEXT),
                description = setting.description.take(FaceLimits.TEXT),
                iconHash = setting.iconHash?.takeIf { hash -> BlobAssembler.isHash(hash) },
                options = setting.options.asSequence()
                    .filter { text(it.id) }
                    .distinctBy { it.id }
                    .take(FaceLimits.OPTIONS)
                    .map { it.copy(name = it.name.take(FaceLimits.TEXT), iconHash = it.iconHash?.takeIf { hash -> BlobAssembler.isHash(hash) }) }
                    .toList(),
                parentSetting = setting.parentSetting.takeIf { parented },
                parentOption = setting.parentOption.takeIf { parented },
            )
        }
        .filter { setting ->
            when (setting.styleKind) {
                StyleKind.LIST -> setting.options.isNotEmpty()
                // A slider's range is a pair of floats: the ends must still be apart, and numbers, as such (review)
                StyleKind.LONG_RANGE -> setting.longMin.toFloat() < setting.longMax.toFloat()
                StyleKind.DOUBLE_RANGE -> setting.doubleMin.toFloat().isFinite() && setting.doubleMax.toFloat().isFinite() && setting.doubleMin.toFloat() < setting.doubleMax.toFloat()
                else -> true
            }
        }
        .distinctBy { Triple(it.id, it.parentSetting, it.parentOption) }
        .take(FaceLimits.SETTINGS)
        .toList(),
)

/**
 * The settings to show for [values], in the watch's order, each with how deep it hangs: those of no parent, and
 * those whose parent is shown and has their option chosen. A parent comes before its children.
 */
fun FaceSchema.shown(values: Map<String, StyleValue>): List<Pair<StyleSetting, Int>> {
    val depths = HashMap<String, Int>()
    return settings.mapNotNull { setting ->
        val parent = setting.parentSetting
        val depth = when {
            parent == null -> 0
            parent in depths && values[parent]?.option == setting.parentOption -> depths.getValue(parent) + 1
            else -> return@mapNotNull null
        }
        // Once: a setting under several options of its parent is one row
        if (setting.id in depths) return@mapNotNull null
        depths[setting.id] = depth
        setting to depth
    }
}

/** [values] as one word, the same for the same values whatever their order: what a picture of them is kept under. */
fun styleKey(values: Collection<StyleValue>): String =
    values.sortedBy { it.setting }.joinToString("|") { "${it.setting}=${it.option ?: it.bool ?: it.long ?: it.double}" }
