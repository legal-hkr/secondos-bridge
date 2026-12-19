package sh.hnet.secondos.backup

import kotlinx.serialization.Serializable
import sh.hnet.secondos.protocol.wire.FaceLimits
import sh.hnet.secondos.protocol.wire.FacePhase
import sh.hnet.secondos.protocol.wire.FacesState
import sh.hnet.secondos.protocol.wire.OptionKeys
import sh.hnet.secondos.protocol.wire.OptionValue
import sh.hnet.secondos.protocol.wire.SetOption

/**
 * The backup of the watch's settings (LOGIKA-5, D84–D86): every option the watch lets the phone change, by its key
 * and value – so an option added later is in the file without a change here –, and its faces: which is on the watch
 * and which its picker shows (faces SPEC §8). A file of its own, apart from the app's ([BackupFile]), told from it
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

/** One option: its key (the phone link's `OptionKeys`) and the one value it has. */
@Serializable
data class WatchBackupOption(val key: String, val bool: Boolean? = null, val number: Long? = null, val string: String? = null)

/**
 * The watch's faces as a backup keeps them: which is on the watch and which its own picker shows, by the watch's own
 * names for them, with the names a person reads. Never their pictures.
 */
@Serializable
data class WatchBackupFaces(val current: String? = null, val faces: List<WatchBackupFace> = emptyList())

@Serializable
data class WatchBackupFace(val id: String, val name: String = "", val visible: Boolean = true)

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
        .filter { kept(it.key) && it.available && it.writable && (it.boolValue != null || it.numberValue != null || it.stringValue != null) }
        .map { WatchBackupOption(it.key, it.boolValue, it.numberValue, it.stringValue) }

    /**
     * What restoring [backup] to a watch that reports [current] takes. A file is whatever someone put in it: keys a
     * backup keeps, each once, no more than a watch could have; a value only of the kind the watch has for that
     * option, and one of those it offers. The brightness mode goes before the level, which means another thing in
     * each mode: with the mode changing, the level is sent whatever the watch's is now – and a level whose mode the
     * backup doesn't say, or the watch doesn't take, isn't restored at all.
     */
    fun plan(backup: WatchBackupFile, current: List<OptionValue>): WatchRestorePlan {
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
            val now = current.firstOrNull { it.key == option.key }
            var value = if (now == null || !now.available || !now.writable) null else value(option, now)
            if (option.key == OptionKeys.BRIGHTNESS && mode == null) value = null
            if (now == null || value == null) {
                left += option.key
                continue
            }
            wanted += value
            val same = value.bool == now.boolValue && value.number == now.numberValue && value.string == now.stringValue
            if (option.key == OptionKeys.BRIGHTNESS_AUTO) {
                mode = value.bool
                modeChanges = !same
            }
            if (!same || (option.key == OptionKeys.BRIGHTNESS && modeChanges)) changes += SetOption(value.key, value.bool, value.string, value.number)
        }
        return WatchRestorePlan(wanted, changes, left)
    }

    /**
     * [option]'s value as the watch takes it: of the kind [now] has, among those it offers – or the one it has now,
     * which it may have been given elsewhere; null for one it doesn't take.
     */
    private fun value(option: WatchBackupOption, now: OptionValue): WatchBackupOption? = when {
        now.boolValue != null -> option.bool?.let { WatchBackupOption(option.key, bool = it) }
        now.numberValue != null -> option.number?.takeIf { now.numberChoices.isEmpty() || it in now.numberChoices || it == now.numberValue }?.let { WatchBackupOption(option.key, number = it) }
        now.stringValue != null -> option.string?.takeIf { text(option.key, it) && (now.stringChoices.isEmpty() || it in now.stringChoices || it == now.stringValue) }?.let { WatchBackupOption(option.key, string = it) }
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
        now == null || want.bool != now.boolValue || want.number != now.numberValue || want.string != now.stringValue
    }.map { it.key }

    /** The faces as a backup keeps them; null for a watch without any to tell of. */
    fun faces(state: FacesState): WatchBackupFaces? =
        if (state.faces.isEmpty()) null else WatchBackupFaces(state.current.takeIf { it.isNotEmpty() }, state.faces.map { WatchBackupFace(it.id, it.name, it.visible) })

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

    /** The restore in numbers: the options and the faces together, what the watch has as asked and what it doesn't. */
    fun count(plan: WatchRestorePlan, faces: WatchFacesPlan, options: List<OptionValue>, facesNow: FacesState?): WatchRestoreCount {
        val missing = missing(plan.wanted, options)
        val missingFaces = facesMissing(faces, facesNow)
        return WatchRestoreCount(
            restored = plan.wanted.size - missing.size + faces.wanted - missingFaces.size,
            total = plan.wanted.size + plan.left.size + faces.wanted + faces.left.size,
            left = plan.left + missing + faces.left + missingFaces,
        )
    }

    private fun faceId(id: String) = id.isNotEmpty() && id.length <= FaceLimits.TEXT

    /** How the faces are named among what wasn't restored, beside the options' keys. */
    const val FACE_CURRENT = "face_current"
    const val FACES_VISIBLE = "faces_visible"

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
