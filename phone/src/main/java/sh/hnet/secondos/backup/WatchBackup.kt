package sh.hnet.secondos.backup

import kotlinx.serialization.Serializable
import sh.hnet.secondos.protocol.wire.OptionKeys
import sh.hnet.secondos.protocol.wire.OptionValue
import sh.hnet.secondos.protocol.wire.SetOption

/**
 * The backup of the watch's settings (LOGIKA-5, D84–D86): every option the watch lets the phone change, by its key
 * and value – so an option added later is in the file without a change here. A file of its own, apart from the
 * app's ([BackupFile]), told from it by [format]. Never what the watch only tells (its serial number, its
 * addresses), nor what the phone can't set (the PIN, Wi-Fi networks, paired devices). Pure Kotlin, unit-tested.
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
