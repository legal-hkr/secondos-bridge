package sh.hnet.secondos.backup

import kotlinx.serialization.Serializable
import sh.hnet.secondos.protocol.wire.FaceLimits
import sh.hnet.secondos.protocol.wire.FacePhase
import sh.hnet.secondos.protocol.wire.FacesState
import sh.hnet.secondos.protocol.wire.KeptStyle
import sh.hnet.secondos.protocol.wire.KeptValue
import sh.hnet.secondos.protocol.wire.OptionKeys
import sh.hnet.secondos.protocol.wire.OptionList
import sh.hnet.secondos.protocol.wire.OptionValue
import sh.hnet.secondos.protocol.wire.SetOption

/**
 * The backup of the watch's settings (LOGIKA-5, D84–D86): every option the watch lets the phone change, by its key
 * and value – so an option added later is in the file without a change here –, and its faces: which is on the watch,
 * which its picker shows and the style the watch keeps for each (faces SPEC §8). A file of its own, apart from the app's ([BackupFile]), told from it
 * by [format]. Never what the watch only tells (its serial number, its addresses), nor what the phone can't set
 * (the PIN, Wi-Fi networks, paired devices), nor a face's picture. Pure Kotlin, unit-tested.
 */
@Serializable
data class WatchBackupFile(
    val format: String = FORMAT,
    val formatVersion: Int = FORMAT_VERSION,
    val appVersion: String,
    val appVersionCode: Long,
    /** ISO 8601, UTC. */
    val createdAt: String,
    /**
     * The watch the backup was made from (owner's D87): which one it is – a digest the watch makes of its serial
     * number, the same for that watch whatever is reset – and its name and model then, for a person. A backup of
     * another watch can be restored (D88): the confirmation says whose it is.
     */
    val watchId: String? = null,
    val watchName: String? = null,
    val watchModel: String? = null,
    /** The watch's SecondOS version when the backup was made, for whoever reads the file. */
    val watchSystem: String? = null,
    val options: List<WatchBackupOption> = emptyList(),
    /** The watch's faces (faces SPEC §8); absent in a backup made before the phone knew of them, or of a watch that doesn't tell. */
    val faces: WatchBackupFaces? = null,
) {
    companion object {
        const val FORMAT = "sh.hnet.secondos.watch"
        const val FORMAT_VERSION = 1
    }
}

/** One option: its key (the phone link's `OptionKeys`) and the one value it has; [list]: several texts in their order (the visible tiles). */
@Serializable
data class WatchBackupOption(val key: String, val bool: Boolean? = null, val number: Long? = null, val string: String? = null, val list: List<String>? = null)

/**
 * The watch's faces as a backup keeps them: which is on the watch and which its own picker shows, by the watch's own
 * names for them, with the names a person reads. Never their pictures.
 *
 * @param styles Whether the backup says what style the watch kept for each face ([WatchBackupFace.style]): a face
 *   without one had none then, and is given none back. False in a backup made before the phone knew of styles, or of
 *   a watch that doesn't tell them: such a backup says nothing of them, and restoring it leaves them as they are
 */
@Serializable
data class WatchBackupFaces(val current: String? = null, val faces: List<WatchBackupFace> = emptyList(), val styles: Boolean = false)

/** @param style The style the watch kept for the face – what a person has set in it, on the watch or from the phone; absent for a face nobody has changed. */
@Serializable
data class WatchBackupFace(val id: String, val name: String = "", val visible: Boolean = true, val style: List<WatchBackupValue>? = null)

/** One setting of a face's style, as the face holds it: the value's bytes in hexadecimal. What they mean only the face says. */
@Serializable
data class WatchBackupValue(val setting: String, val value: String = "")

/**
 * What restoring a backup's styles of its faces to a watch comes to, worked out before anything is sent.
 *
 * @param set What to send: the faces the watch keeps another style for now, each with the one it is to keep (without
 *   values: none)
 * @param wanted The faces whose style the restore answers for – the backup has one for them, or the watch keeps one
 *   the backup doesn't –, as the watch should keep them afterwards
 * @param left What the backup has and this watch can't take, named as the options' keys are
 */
data class WatchStylesPlan(val set: List<KeptStyle>, val wanted: List<KeptStyle>, val left: List<String>)

/**
 * What restoring a backup's faces to a watch comes to, worked out before anything is sent. The current face goes
 * first: the one that was on the watch can then be hidden.
 *
 * @param current The face to make the current one: the watch has it, and another is on it now – or it is, and
 *   didn't start (a face that failed can be chosen again)
 * @param visible The faces to show or hide: the watch has them and shows them otherwise now
 * @param wantedCurrent The face that should be on the watch afterwards, when the backup names one this watch has
 * @param wantedVisible The backup's faces this watch has, as its picker should show them afterwards – but for hiding
 *   the face that will be on the watch, which a watch never does
 * @param left What the backup has and this watch can't take, named as the options' keys are
 */
data class WatchFacesPlan(val current: String?, val visible: List<WatchBackupFace>, val wantedCurrent: String?, val wantedVisible: List<WatchBackupFace>, val left: List<String>) {
    /** How many things of the backup this watch can have as asked. */
    val wanted: Int get() = (if (wantedCurrent != null) 1 else 0) + wantedVisible.size
}

/** How a restore ended, in numbers: [restored] of [total] things of the backup are on the watch as it has them; [left]: the others, named. */
data class WatchRestoreCount(val restored: Int, val total: Int, val left: List<String>)

/**
 * What restoring a backup to a watch comes to, worked out before anything is sent.
 *
 * @param wanted The backup's options this watch has and takes, with the values they are to have
 * @param changes What to send, in order: those of [wanted] the watch has otherwise now
 * @param left The keys of what the backup has and this watch doesn't take: an option it lacks or keeps to itself, a
 *   value it doesn't offer
 */
data class WatchRestorePlan(val wanted: List<WatchBackupOption>, val changes: List<SetOption>, val left: List<String>)

object WatchBackup {
    /** A watch's identifier as a watch writes one (lower-case hexadecimal), or null: from the link or a file, it is whatever was sent. */
    fun id(value: String?): String? = value?.takeIf { ID.matches(it) }

    /**
     * The backup is of another watch than [watch]: known only when both say which they are – an older file, or a
     * watch that doesn't say, can't be told apart, and nothing is claimed.
     */
    fun ofAnother(backup: WatchBackupFile, watch: String?): Boolean {
        val made = id(backup.watchId) ?: return false
        return id(watch)?.let { it != made } ?: false
    }

    /** "secondos_watch_1a2b3c4d_backup_20261219_142005.json": the watch's identifier, shortened, tells the backups of several watches apart. */
    fun fileName(watch: String?, stamp: String): String = "secondos_watch_${id(watch)?.let { it.take(ID_IN_NAME) + "_" }.orEmpty()}backup_$stamp.json"

    /**
     * Whether [key] is one a backup keeps: a key as the link writes them; not what the watch only tells of itself
     * (also when a watch forgets to say so), and not a state of the moment – battery saver on or off is where the
     * watch happened to be, not a setting to bring back (its level and its turning off when charged are).
     */
    private fun kept(key: String): Boolean = KEY.matches(key) && !key.startsWith(TOLD) && key !in STATES

    /** The options as a backup keeps them: what the watch has, lets the phone change, and has a value for. */
    fun snapshot(options: List<OptionValue>): List<WatchBackupOption> = options
        .filter { kept(it.key) && it.available && it.writable && (it.boolValue != null || it.numberValue != null || it.stringValue != null || it.listValue != null) }
        .map { WatchBackupOption(it.key, it.boolValue, it.numberValue, it.stringValue, it.listValue?.values) }

    /**
     * What restoring [backup] to a watch that reports [current] takes. A file is whatever someone put in it: keys a
     * backup keeps, each once, no more than a watch could have; a value only of the kind the watch has for that
     * option, and one of those it offers. The brightness mode goes before the level, which is manual brightness's
     * alone: a watch whose brightness is automatic tells its level without taking one, so the level is judged by the
     * mode the watch will be in, and with the mode changing it is sent whatever the watch's is now. A level beside
     * automatic brightness (older backups kept a correction there, which watches no longer have) is no part of the
     * backup; one whose mode the backup doesn't say, or the watch doesn't take, isn't restored.
     *
     * @param offered What an option of several texts takes, by its key (the tiles the watch has, [lists]): what of the
     *   backup's isn't there is passed over. One the watch didn't say it for isn't restored
     */
    fun plan(backup: WatchBackupFile, current: List<OptionValue>, offered: Map<String, Set<String>> = emptyMap()): WatchRestorePlan {
        val wanted = ArrayList<WatchBackupOption>()
        val changes = ArrayList<SetOption>()
        val left = ArrayList<String>()
        val options = backup.options.asSequence()
            .filter { kept(it.key) }
            .distinctBy { it.key }
            .take(MAX_OPTIONS)
            .sortedBy { if (it.key == OptionKeys.BRIGHTNESS_AUTO) 0 else 1 }
            .toList()
        // The brightness mode the watch will be in once restored, when the backup says it and the watch takes it
        var mode: Boolean? = null
        var modeChanges = false
        for (option in options) {
            val level = option.key == OptionKeys.BRIGHTNESS
            if (level && mode == true) continue
            val now = current.firstOrNull { it.key == option.key }
            val taken = now != null && now.available && (now.writable || (level && mode == false))
            var value = if (now == null || !taken) null else value(option, now, offered[option.key])
            if (level && mode == null) value = null
            if (now == null || value == null) {
                left += option.key
                continue
            }
            wanted += value
            val same = value.hadBy(now)
            if (option.key == OptionKeys.BRIGHTNESS_AUTO) {
                mode = value.bool
                modeChanges = !same
            }
            if (!same || (level && modeChanges)) changes += SetOption(value.key, value.bool, value.string, value.number, value.list?.let(::OptionList))
        }
        return WatchRestorePlan(wanted, changes, left)
    }

    /** The options of [current] that take several texts [backup] has: what they take isn't in them, it is a list the watch sends when asked ([OptionValue.choicesHash]). */
    fun lists(backup: WatchBackupFile, current: List<OptionValue>): List<OptionValue> {
        val keys = backup.options.filter { it.list != null }.map { it.key }
        return current.filter { it.listValue != null && it.key in keys }
    }

    /** Whether the watch has the option as asked. */
    private fun WatchBackupOption.hadBy(now: OptionValue): Boolean = bool == now.boolValue && number == now.numberValue && string == now.stringValue && list == now.listValue?.values

    /**
     * [option]'s value as the watch takes it: of the kind [now] has, among those it offers – or the one it has now,
     * which it may have been given elsewhere; null for one it doesn't take. Of several texts those in [offered].
     */
    private fun value(option: WatchBackupOption, now: OptionValue, offered: Set<String>?): WatchBackupOption? = when {
        now.boolValue != null -> option.bool?.let { WatchBackupOption(option.key, bool = it) }
        now.numberValue != null -> option.number?.takeIf { now.numberChoices.isEmpty() || it in now.numberChoices || it == now.numberValue }?.let { WatchBackupOption(option.key, number = it) }
        now.stringValue != null -> option.string?.takeIf { text(option.key, it) && (now.stringChoices.isEmpty() || it in now.stringChoices || it == now.stringValue) }?.let { WatchBackupOption(option.key, string = it) }
        now.listValue != null -> option.list?.let { list -> offered?.let { WatchBackupOption(option.key, list = list.filter { one -> one in it }.distinct()) } }
        else -> null
    }

    /**
     * A text the watch would keep as written: no control characters, not longer than the link carries; the watch's
     * name as its own page takes one (the watch trims and cuts a name – it would be renamed and still count as not
     * restored).
     */
    private fun text(key: String, value: String): Boolean = when {
        value.any { it.isISOControl() } || value.length > MAX_TEXT -> false
        key == OptionKeys.WATCH_NAME -> value.isNotEmpty() && value == value.trim() && value.length <= MAX_NAME
        else -> true
    }

    /** Those of [wanted] the watch doesn't have as asked, by key: what it didn't take. */
    fun missing(wanted: List<WatchBackupOption>, current: List<OptionValue>): List<String> = wanted.filter { want ->
        val now = current.firstOrNull { it.key == want.key }
        now == null || !want.hadBy(now)
    }.map { it.key }

    /**
     * The faces as a backup keeps them; null for a watch without any to tell of. [kept]: the styles the watch keeps
     * for them, null when it didn't say – the backup then says nothing of styles.
     */
    fun faces(state: FacesState, kept: List<KeptStyle>? = null): WatchBackupFaces? {
        if (state.faces.isEmpty()) return null
        val styles = kept?.associateBy { it.id }
        return WatchBackupFaces(
            current = state.current.takeIf { it.isNotEmpty() },
            faces = state.faces.map { face ->
                WatchBackupFace(face.id, face.name, face.visible, styles?.get(face.id)?.values?.takeIf { it.isNotEmpty() }?.map { WatchBackupValue(it.setting, it.value) })
            },
            styles = styles != null,
        )
    }

    /**
     * What restoring [backup]'s faces to a watch that reports [now] takes ([now] null: a watch that says nothing of
     * its faces – none of it can be restored). A file is whatever someone put in it: ids as the link carries them,
     * each once, no more than a watch could have. A face the watch doesn't have is passed over – there is nothing of
     * it to set –, but the current one, which is then left as not restored.
     */
    fun facesPlan(backup: WatchBackupFaces?, now: FacesState?): WatchFacesPlan {
        val kept = backup?.faces.orEmpty().asSequence()
            .filter { faceId(it.id) }
            .distinctBy { it.id }
            .take(FaceLimits.FACES)
            .map { it.copy(name = it.name.filterNot(Char::isISOControl).take(FaceLimits.TEXT)) }
            .toList()
        val current = backup?.current?.takeIf(::faceId)
        if (now == null) return WatchFacesPlan(null, emptyList(), null, emptyList(), listOfNotNull(current?.let { FACE_CURRENT }, FACES_VISIBLE.takeIf { kept.isNotEmpty() }))
        val has = now.faces.associateBy { it.id }
        val wantedCurrent = current?.takeIf { it in has }
        val after = wantedCurrent ?: now.current
        val wantedVisible = kept.filter { it.id in has && (it.visible || it.id != after) }
        return WatchFacesPlan(
            current = wantedCurrent?.takeIf { it != now.current || now.facePhase == FacePhase.FAILED },
            visible = wantedVisible.filter { has.getValue(it.id).visible != it.visible },
            wantedCurrent = wantedCurrent,
            wantedVisible = wantedVisible,
            left = listOfNotNull(FACE_CURRENT.takeIf { current != null && wantedCurrent == null }),
        )
    }

    /**
     * What of [plan] the watch doesn't have as asked, named as the options' keys are, a face by the name the watch
     * gives it (the file's is whatever the file holds; review). The current face counts as had only once it runs –
     * one that is still starting isn't there yet ([facesSettled] says whether to wait), one that didn't start isn't
     * there at all.
     */
    fun facesMissing(plan: WatchFacesPlan, now: FacesState?): List<String> = buildList {
        if (plan.wantedCurrent != null && (now?.current != plan.wantedCurrent || now.facePhase == FacePhase.STARTING || now.facePhase == FacePhase.FAILED)) add(FACE_CURRENT)
        plan.wantedVisible.forEach { face ->
            val has = now?.faces?.firstOrNull { it.id == face.id }
            if (has?.visible != face.visible) add("$FACES_VISIBLE (${(has?.name ?: face.name).filterNot(Char::isISOControl).ifEmpty { face.id }})")
        }
    }

    /**
     * Whether the watch's word [now] is its last on the faces' restore, once it answered the [asked]th choice of the
     * session: everything is as asked, or what isn't won't come by waiting – but a current face still starting, and
     * a state that doesn't count the last choice yet.
     */
    fun facesSettled(plan: WatchFacesPlan, now: FacesState?, asked: Int): Boolean {
        now ?: return false
        if (now.answered < asked) return false
        return !(plan.wantedCurrent != null && now.current == plan.wantedCurrent && now.facePhase == FacePhase.STARTING)
    }

    /**
     * What restoring [backup]'s styles of its faces takes, for a watch that reports the faces [now] and keeps the
     * styles [kept] (either null: a watch that doesn't say – nothing of them can be restored). Only a backup that
     * says what was kept has any ([WatchBackupFaces.styles]). A face the watch doesn't have is passed over, as its
     * place in the picker is. For one it has, the backup's style takes the place of the watch's, and a face the
     * backup has no style for is given none: the backup is the watch as it was then. A file is whatever someone put
     * in it: a style the link doesn't carry whole isn't sent at all, and is left as not restored.
     */
    fun stylesPlan(backup: WatchBackupFaces?, now: FacesState?, kept: List<KeptStyle>?): WatchStylesPlan {
        if (backup == null || !backup.styles) return WatchStylesPlan(emptyList(), emptyList(), emptyList())
        val faces = backup.faces.asSequence().filter { faceId(it.id) }.distinctBy { it.id }.take(FaceLimits.FACES).toList()
        if (now == null || kept == null) return WatchStylesPlan(emptyList(), emptyList(), listOfNotNull(FACE_STYLES.takeIf { faces.any { !it.style.isNullOrEmpty() } }))
        val has = now.faces.associateBy { it.id }
        val keeps = kept.associate { it.id to it.values.asMap() }
        val set = ArrayList<KeptStyle>()
        val wanted = ArrayList<KeptStyle>()
        val left = ArrayList<String>()
        for (face in faces) {
            val there = has[face.id] ?: continue
            val style = KeptStyle(face.id, face.style.orEmpty().map { KeptValue(it.setting, it.value) })
            if (!style.carried) {
                left += styleName(there.name, face.id)
                continue
            }
            val keptNow = keeps[face.id].orEmpty()
            // Nothing kept then, nothing kept now: nothing to answer for
            if (style.values.isEmpty() && keptNow.isEmpty()) continue
            wanted += style
            if (style.values.asMap() != keptNow) set += style
        }
        return WatchStylesPlan(set, wanted, left)
    }

    /**
     * What of [plan] the watch doesn't keep as asked, by the name the watch gives the face. [kept]: the styles it
     * keeps now; null when it didn't say after the last one was sent – what was to change then isn't known to have,
     * what was as asked before still is.
     */
    fun stylesMissing(plan: WatchStylesPlan, kept: List<KeptStyle>?, now: FacesState?): List<String> {
        val keeps = kept?.associate { it.id to it.values.asMap() }
        return plan.wanted
            .filter { want -> if (keeps == null) plan.set.any { it.id == want.id } else keeps[want.id].orEmpty() != want.values.asMap() }
            .map { want -> styleName(now?.faces?.firstOrNull { it.id == want.id }?.name.orEmpty(), want.id) }
    }

    private fun List<KeptValue>.asMap(): Map<String, String> = associate { it.setting to it.value }

    private fun styleName(name: String, id: String) = "$FACE_STYLE (${name.filterNot(Char::isISOControl).ifEmpty { id }})"

    /** The restore in numbers: the options, the faces and their styles together, what the watch has as asked and what it doesn't. */
    fun count(plan: WatchRestorePlan, faces: WatchFacesPlan, styles: WatchStylesPlan, options: List<OptionValue>, facesNow: FacesState?, kept: List<KeptStyle>?): WatchRestoreCount {
        val missing = missing(plan.wanted, options)
        val missingFaces = facesMissing(faces, facesNow)
        val missingStyles = stylesMissing(styles, kept, facesNow)
        return WatchRestoreCount(
            restored = plan.wanted.size - missing.size + faces.wanted - missingFaces.size + styles.wanted.size - missingStyles.size,
            total = plan.wanted.size + plan.left.size + faces.wanted + faces.left.size + styles.wanted.size + styles.left.size,
            left = plan.left + missing + faces.left + missingFaces + styles.left + missingStyles,
        )
    }

    private fun faceId(id: String) = id.isNotEmpty() && id.length <= FaceLimits.TEXT

    /** How the faces are named among what wasn't restored, beside the options' keys. */
    const val FACE_CURRENT = "face_current"
    const val FACES_VISIBLE = "faces_visible"
    const val FACE_STYLE = "face_style"
    const val FACE_STYLES = "face_styles"

    private val KEY = Regex("[a-z][a-z0-9_]{0,63}")
    private val ID = Regex("[0-9a-f]{8,64}")
    private const val ID_IN_NAME = 8
    private const val TOLD = "about_"
    private val STATES = setOf(OptionKeys.BATTERY_SAVER)
    private const val MAX_OPTIONS = 200
    private const val MAX_TEXT = 200

    /** The longest name the watch keeps (its Settings' `cleanName`; the phone's own name dialog has the same limit). */
    const val MAX_NAME = 30
}
