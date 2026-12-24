package sh.hnet.secondos.protocol.wire

import kotlinx.serialization.KSerializer
import kotlinx.serialization.Serializable
import kotlinx.serialization.protobuf.ProtoBuf
import kotlinx.serialization.protobuf.ProtoIntegerType
import kotlinx.serialization.protobuf.ProtoNumber
import kotlinx.serialization.protobuf.ProtoPacked
import kotlinx.serialization.protobuf.ProtoType
import kotlinx.serialization.serializer
import kotlin.reflect.KClass

/**
 * The protocol's messages inside the encrypted channel (LOGIKA-2 §5). Rules, kept by the golden-bytes tests: every
 * field has an explicit number; numbers are never reused; new fields are optional; enumerations travel as numbers
 * and read an unknown number as "unknown"; an unknown message is answered with [Unsupported], never a disconnect.
 */
sealed interface Message

/** The versions this build speaks. */
object Versions {
    /** The fixed core: transport frames, [Open], [Refusal], [Hello], [Goodbye], [Unsupported], [Ping]. Never changes. */
    const val CORE = 1

    /** The protocol as a whole; both sides use the highest version in both ranges. */
    const val PROTOCOL_MIN = 1
    const val PROTOCOL_MAX = 1
}

/** Who sent a message to which service: the services each side announces in [Hello]. */
enum class Service(val id: Int, val version: Int) {
    CORE(0, 1),
    DEVICE(1, 1),
    TIME(2, 1),
    OPTIONS(3, 1),
    PAIRING(4, 1),
    NOTIFICATIONS(5, 1),
    MEDIA(6, 1),
    BLOBS(7, 1),
    /**
     * 2: editing the face on the watch ([FaceStyleRequest] and what follows it). 3: the styles the watch keeps for
     * its faces, for a backup of the watch ([KeptStylesRequest] and what follows it).
     */
    FACES(8, 3),

    /**
     * What the watch measured, on its way to the phone's Health Connect ([HealthWanted] and what follows it). 2: the
     * workouts ([HealthWorkout] and what follows it); quarters of an hour in parts ([HealthSegment.parts]), and those
     * without steps.
     */
    HEALTH(9, 2),
}

// ---- Core (service 0) ----

@Serializable
class Hello(
    @ProtoNumber(1) val coreVersion: Int,
    @ProtoNumber(2) val protocolMin: Int,
    @ProtoNumber(3) val protocolMax: Int,
    @ProtoNumber(4) val services: List<ServiceVersion> = emptyList(),
    @ProtoNumber(5) val device: DeviceInfo? = null,
    /** The phone app: the oldest and the newest SecondOS it knows, for the watch's version messages (watch SPEC §3.3). */
    @ProtoNumber(6) val systemMin: String? = null,
    @ProtoNumber(7) val systemMax: String? = null,
) : Message

@Serializable
data class ServiceVersion(@ProtoNumber(1) val id: Int, @ProtoNumber(2) val version: Int)

@Serializable
data class DeviceInfo(
    @ProtoNumber(1) val name: String? = null,
    @ProtoNumber(2) val manufacturer: String? = null,
    @ProtoNumber(3) val model: String? = null,
    /** "SecondOS" on the watch, "Android" on the phone. */
    @ProtoNumber(4) val system: String? = null,
    @ProtoNumber(5) val systemVersion: String? = null,
    @ProtoNumber(6) val appVersion: String? = null,
)

/** The last message before closing; [reason] is a [GoodbyeReason] code. */
@Serializable
data class Goodbye(@ProtoNumber(1) val reason: Int, @ProtoNumber(2) val detail: String? = null) : Message {
    val goodbyeReason: GoodbyeReason get() = GoodbyeReason.of(reason)
}

enum class GoodbyeReason(val code: Int) {
    UNKNOWN(0),

    /** No protocol version in both ranges; [Hello] says which side is older. */
    VERSION(1),

    /** The sender forgot the other side (keys destroyed). */
    FORGOTTEN(2),

    /** The sender is shutting down or turning Bluetooth off. */
    CLOSING(3),

    /** The other side broke the protocol. */
    PROTOCOL_ERROR(4);

    companion object {
        fun of(code: Int) = entries.firstOrNull { it.code == code } ?: UNKNOWN
    }
}

/** The answer to a message of a service or type the receiver doesn't know. */
@Serializable
data class Unsupported(@ProtoNumber(1) val service: Int, @ProtoNumber(2) val type: Int) : Message

@Serializable
data class Ping(@ProtoNumber(1) val nonce: Long = 0) : Message

@Serializable
data class Pong(@ProtoNumber(1) val nonce: Long = 0) : Message

// ---- Device (service 1): synchronized state, each side its own ----

@Serializable
data class DeviceState(
    @ProtoNumber(1) val revision: Long,
    /** 0–100; absent when unknown. */
    @ProtoNumber(2) val batteryLevel: Int? = null,
    @ProtoNumber(3) val charging: Boolean? = null,
    @ProtoNumber(4) val name: String? = null,
) : Message

// ---- Time (service 2) ----

/** The watch asks for the time; it times the round trip itself (LOGIKA-2 §5). */
@Serializable
data class TimeRequest(@ProtoNumber(1) val nonce: Long = 0) : Message

@Serializable
data class TimeResponse(
    @ProtoNumber(1) val nonce: Long = 0,
    @ProtoNumber(2) @ProtoType(ProtoIntegerType.SIGNED) val utcMillis: Long,
    /** The IANA identifier, e.g. "Europe/Warsaw". */
    @ProtoNumber(3) val zoneId: String,
    @ProtoNumber(4) @ProtoType(ProtoIntegerType.SIGNED) val offsetMillis: Int,
    @ProtoNumber(5) @ProtoType(ProtoIntegerType.SIGNED) val nextTransitionUtcMillis: Long? = null,
    @ProtoNumber(6) @ProtoType(ProtoIntegerType.SIGNED) val nextOffsetMillis: Int? = null,
) : Message

/** The phone's time or zone changed: the watch asks again. */
@Serializable
data class TimeChanged(@ProtoNumber(1) val zoneChanged: Boolean = false) : Message

/** The watch's own time settings, for the phone's time row (SPEC §4.7.3). */
@Serializable
data class WatchTimeStatus(
    @ProtoNumber(1) val zoneFromPhone: Boolean,
    @ProtoNumber(2) val zoneId: String,
) : Message

// ---- Options (service 3): the watch's options, kept on the watch (LOGIKA-2 §8) ----

@Serializable
data class OptionsState(
    @ProtoNumber(1) val revision: Long,
    @ProtoNumber(2) val options: List<OptionValue> = emptyList(),
) : Message

@Serializable
data class OptionValue(
    /** One of [OptionKeys]; an unknown key is ignored by the phone. */
    @ProtoNumber(1) val key: String,
    @ProtoNumber(2) val boolValue: Boolean? = null,
    @ProtoNumber(3) val stringValue: String? = null,
    /** False: shown as "Wkrótce" (not on the watch yet). */
    @ProtoNumber(4) val available: Boolean = true,
    /** False: the phone shows it but can't change it (what the watch only tells: its model, its addresses). */
    @ProtoNumber(5) val writable: Boolean = true,
    /** A number: a level, a time in milliseconds, a step – what it counts is its key's ([OptionKeys]). */
    @ProtoNumber(6) @ProtoType(ProtoIntegerType.SIGNED) val numberValue: Long? = null,
    /** The numbers the option takes, in the watch's order: the phone offers these and no others. */
    @ProtoNumber(7) @ProtoType(ProtoIntegerType.SIGNED) val numberChoices: List<Long> = emptyList(),
    /** The texts the option takes (a language's tag), as [numberChoices]. */
    @ProtoNumber(8) val stringChoices: List<String> = emptyList(),
    /**
     * The texts the option takes when they are many and have names and pictures (the watch's apps): the hash of an
     * [OptionChoices], which the phone asks for as a blob ([BlobRequest]) – once, not with every state.
     */
    @ProtoNumber(9) val choicesHash: String? = null,
    /** Several of its choices in an order (the tiles beside the face). */
    @ProtoNumber(10) val listValue: OptionList? = null,
)

/** The value of an option that takes several texts in an order: a message of its own, as none of them is a value too – which a repeated field can't tell from no value. */
@Serializable
data class OptionList(@ProtoNumber(1) val values: List<String> = emptyList())

/** An option's choices that travel as a blob ([OptionValue.choicesHash]): each value with the name to show for it. */
@Serializable
data class OptionChoices(@ProtoNumber(1) val choices: List<OptionChoice> = emptyList()) {
    fun encode(): ByteArray = Codec.protoBuf.encodeToByteArray(serializer(), this)

    companion object {
        /** Null for bytes that aren't one. */
        fun decode(bytes: ByteArray): OptionChoices? = try {
            Codec.protoBuf.decodeFromByteArray(serializer(), bytes)
        } catch (e: kotlinx.serialization.SerializationException) {
            null
        } catch (e: IllegalArgumentException) {
            null
        } catch (e: IndexOutOfBoundsException) {
            // Cut short inside a field, as Codec's own reading meets it
            null
        }
    }
}

/**
 * One choice: the [value] the option takes, its [label] in the watch's language (empty: the phone names it – the
 * choice of nothing), and its picture's hash, asked for as a blob (an app's icon). [detail]: a second line, whose it
 * is (a tile's app, called otherwise than the tile). [sign]: the picture is a shape in one color, to be drawn in the
 * phone's own; otherwise it is shown as it is.
 */
@Serializable
data class OptionChoice(
    @ProtoNumber(1) val value: String,
    @ProtoNumber(2) val label: String = "",
    @ProtoNumber(3) val iconHash: String? = null,
    @ProtoNumber(4) val detail: String = "",
    @ProtoNumber(5) val sign: Boolean = false,
)

/** The phone changes an option; the watch applies it and sends a new [OptionsState]. */
@Serializable
data class SetOption(
    @ProtoNumber(1) val key: String,
    @ProtoNumber(2) val boolValue: Boolean? = null,
    @ProtoNumber(3) val stringValue: String? = null,
    @ProtoNumber(4) @ProtoType(ProtoIntegerType.SIGNED) val numberValue: Long? = null,
    /** All of them in their order, not a change of the watch's; one the watch doesn't have is passed over. */
    @ProtoNumber(5) val listValue: OptionList? = null,
) : Message

/**
 * The options' keys, as the watch's apps name them: the bridge passes on whatever the watch's Settings and launcher
 * offer, so a new option is a key here and a row on the phone (LOGIKA-5).
 */
object OptionKeys {
    // The launcher's ("Ekran główny")
    const val WRIST_RAISE = "wrist_raise"
    const val TAP_TO_WAKE = "tap_to_wake"
    const val MEDIA_AUTO_SHOW = "media_auto_show"

    /** The app a button opens: its component, flattened; empty for none. One of the choices behind [OptionValue.choicesHash]. */
    const val BUTTON_TOP = "button_top"
    const val BUTTON_BOTTOM = "button_bottom"

    /** The tiles beside the watch face, an [OptionValue.listValue]: the visible ones in their order. The choices behind [OptionValue.choicesHash] are all there are, A–Z. */
    const val TILES = "tiles"

    // Display
    const val ALWAYS_ON = "always_on"
    const val BRIGHTNESS_AUTO = "display_brightness_auto"

    /** A step of [OptionValue.numberChoices], tenths of the full: manual brightness's level. With automatic brightness the watch tells what that last chose and takes none ([OptionValue.writable] false). */
    const val BRIGHTNESS = "display_brightness"

    /** Milliseconds. */
    const val TIMEOUT = "display_timeout"

    /** A step: 0 small, 1 the default, each next one larger. */
    const val FONT_SIZE = "display_font_size"

    // Vibration: 0 off, 1 low, 2 medium, 3 high (a watch that can't set the strength offers 0 and 2)
    const val VIBRATION_NOTIFICATIONS = "vibration_notifications"
    const val VIBRATION_TOUCH = "vibration_touch"

    // Battery
    const val BATTERY_SAVER = "battery_saver"

    /** The battery's percentage at which the saver comes on by itself; 0 never. */
    const val BATTERY_SAVER_AUTO = "battery_saver_auto"
    const val BATTERY_SAVER_OFF_CHARGED = "battery_saver_off_charged"

    const val LOCATION = "location"

    // System
    /** A BCP 47 tag, one of [OptionValue.stringChoices]. */
    const val LANGUAGE = "language"

    /** "24", "12", or empty for the language's own. */
    const val TIME_FORMAT = "time_format"

    // About: the name, and what the watch only tells
    const val WATCH_NAME = "watch_name"

    /** Which watch this is, the same whatever is reset or paired again: a digest the watch makes of its serial number (the number stays on the watch). */
    const val ABOUT_ID = "about_id"
    const val ABOUT_MODEL = "about_model"
    const val ABOUT_SECONDOS = "about_secondos"
    const val ABOUT_ANDROID = "about_android"
    const val ABOUT_SECURITY_PATCH = "about_security_patch"
    const val ABOUT_BUILD = "about_build"
    const val ABOUT_SERIAL = "about_serial"
    const val ABOUT_WIFI_MAC = "about_wifi_mac"
    const val ABOUT_BT_ADDRESS = "about_bt_address"

    /** How long the watch has been running, in milliseconds, when it said so: the phone counts on from when it heard. */
    const val ABOUT_UPTIME = "about_uptime"

    /** Bytes. */
    const val ABOUT_STORAGE = "about_storage"

    // The watch's switches of what it takes from the phone (Settings S23): the bridge's own.
    const val FROM_PHONE_NOTIFICATIONS = "from_phone_notifications"
    const val FROM_PHONE_MEDIA = "from_phone_media"
    const val FROM_PHONE_HEALTH = "from_phone_health"
    const val FROM_PHONE_TIME = "from_phone_time"
}

// ---- Pairing (service 4) ----

/** The sender forgot the other side; the receiver forgets too (LOGIKA-2 §6). */
@Serializable
data class Forget(@ProtoNumber(1) val reason: Int = 0) : Message

// ---- Notifications (service 5): the phone's notifications on the watch, the phone their owner (LOGIKA-3 §3) ----

/**
 * The watch's switch "Powiadomienia z telefonu": sent after Hello and when it changes. Wanted, the phone answers with
 * a [NotificationSet] and a [NotificationPosted] for each notification it has; not wanted, it sends nothing more.
 */
@Serializable
data class NotificationsWanted(@ProtoNumber(1) val wanted: Boolean) : Message

/**
 * The keys of every notification the phone has for the watch – its newest [NotificationLimits.SHOWN] – at the start of
 * a session: the watch drops what isn't among them. With it a removal missed while the link was down repairs itself
 * and nothing old comes back.
 */
@Serializable
data class NotificationSet(@ProtoNumber(1) val keys: List<String> = emptyList()) : Message

/**
 * A new notification, or one that changed (the same [PhoneNotification.key]). [silent]: not news – the set sent again
 * at the start of a session, or an older notification that has room on the watch now; the watch shows it without
 * alerting.
 */
@Serializable
data class NotificationPosted(@ProtoNumber(1) val notification: PhoneNotification, @ProtoNumber(2) val silent: Boolean = false) : Message

/** Gone on the phone. */
@Serializable
data class NotificationRemoved(@ProtoNumber(1) val key: String) : Message

/**
 * Dismissed on the watch: the phone cancels it, unless it has posted a newer one under the same key since (a chat's
 * next message): [postTime] is the [PhoneNotification.postTime] the watch saw.
 */
@Serializable
data class DismissNotification(@ProtoNumber(1) val key: String, @ProtoNumber(2) @ProtoType(ProtoIntegerType.SIGNED) val postTime: Long = 0) : Message

@Serializable
data class PhoneNotification(
    /** The phone's key of the notification (`StatusBarNotification.getKey`). */
    @ProtoNumber(1) val key: String,
    @ProtoNumber(2) val packageName: String,
    @ProtoNumber(3) val appName: String,
    /** The app icon's SHA-256 in hexadecimal: the watch asks for an icon it doesn't have ([IconRequest]). */
    @ProtoNumber(4) val iconHash: String? = null,
    @ProtoNumber(5) val title: String? = null,
    @ProtoNumber(6) val text: String? = null,
    @ProtoNumber(7) val bigText: String? = null,
    @ProtoNumber(8) @ProtoType(ProtoIntegerType.SIGNED) val time: Long = 0,
    @ProtoNumber(9) val category: String? = null,
    /** Android's importance, 0–5 (`NotificationManager.IMPORTANCE_*`). */
    @ProtoNumber(10) val importance: Int = 3,
    @ProtoNumber(11) val group: String? = null,
    @ProtoNumber(12) val sortKey: String? = null,
    /** Android's lock screen visibility: 1 public, 0 private, −1 secret. */
    @ProtoNumber(13) @ProtoType(ProtoIntegerType.SIGNED) val visibility: Int = 0,
    @ProtoNumber(14) val publicTitle: String? = null,
    @ProtoNumber(15) val publicText: String? = null,
    /** False: Android doesn't let the phone app cancel it, so the watch doesn't offer to. */
    @ProtoNumber(16) val dismissable: Boolean = true,
    @ProtoNumber(17) val conversationTitle: String? = null,
    @ProtoNumber(18) val groupConversation: Boolean = false,
    @ProtoNumber(19) val messages: List<PhoneMessage> = emptyList(),
    @ProtoNumber(20) val subText: String? = null,
    /** When the phone last posted it (`StatusBarNotification.getPostTime`): its version, and what the newest are counted by. */
    @ProtoNumber(21) @ProtoType(ProtoIntegerType.SIGNED) val postTime: Long = 0,
    /** The app asked to alert only once (`Notification.FLAG_ONLY_ALERT_ONCE`): its changes don't alert again. */
    @ProtoNumber(22) val alertOnce: Boolean = false,
    /** What the watch may do with it on the phone ([RunAction]), in the app's order. */
    @ProtoNumber(23) val actions: List<PhoneAction> = emptyList(),
    /**
     * The notification's picture (`BigPictureStyle`), its SHA-256 in hexadecimal: the watch asks for one it doesn't
     * have ([BlobRequest]). At most [NotificationLimits.PICTURE_PX] a side. A conversation's is its message's ([PhoneMessage.pictureHash]).
     */
    @ProtoNumber(24) val pictureHash: String? = null,
    /** Whose it is (the notification's large icon: in a conversation the other person's or the group's picture), as [pictureHash]; a square of [NotificationLimits.AVATAR_PX]. */
    @ProtoNumber(25) val avatarHash: String? = null,
)

/**
 * An action of a notification (`Notification.Action`). [index] is its place among the notification's actions on the
 * phone, what [RunAction] names it by. [reply]: it takes a text (`RemoteInput`) – one of [choices], the app's own
 * suggestions, or, with [freeForm], any text.
 */
@Serializable
data class PhoneAction(
    @ProtoNumber(1) val index: Int,
    @ProtoNumber(2) val title: String,
    @ProtoNumber(3) val reply: Boolean = false,
    @ProtoNumber(4) val choices: List<String> = emptyList(),
    @ProtoNumber(5) val freeForm: Boolean = false,
)

/**
 * One message of a conversation (`MessagingStyle`). [sender] absent: the phone's user. [pictureHash]: the picture sent
 * with it, as [PhoneNotification.pictureHash] – its [text] then stands in for it where the picture can't be shown.
 */
@Serializable
data class PhoneMessage(
    @ProtoNumber(1) val sender: String? = null,
    @ProtoNumber(2) val text: String,
    @ProtoNumber(3) @ProtoType(ProtoIntegerType.SIGNED) val time: Long = 0,
    @ProtoNumber(4) val pictureHash: String? = null,
)

/** The watch asks for an icon by its hash. */
@Serializable
data class IconRequest(@ProtoNumber(1) val hash: String) : Message

/** An icon: a PNG, [NotificationLimits.ICON_PX] square. */
@Serializable
class IconData(@ProtoNumber(1) val hash: String, @ProtoNumber(2) val png: ByteArray) : Message

/**
 * The watch runs an action of the notification [key]: the phone sends the app's intent, with [text] for a reply, and
 * answers with an [ActionResult] carrying the same [id]. The action is named by its [index] and [title] as the watch
 * has them: a notification that changed meanwhile (a chat's next message) still takes it, one whose actions changed
 * doesn't.
 */
@Serializable
data class RunAction(
    @ProtoNumber(1) val id: Int,
    @ProtoNumber(2) val key: String,
    @ProtoNumber(3) val index: Int = 0,
    @ProtoNumber(4) val title: String = "",
    @ProtoNumber(5) val text: String? = null,
) : Message

/** How a [RunAction] ended: one of [ActionOutcome]'s codes. */
@Serializable
data class ActionResult(@ProtoNumber(1) val id: Int, @ProtoNumber(2) val outcome: Int = 0) : Message {
    val actionOutcome: ActionOutcome get() = ActionOutcome.entries.firstOrNull { it.code == outcome } ?: ActionOutcome.FAILED
}

enum class ActionOutcome(val code: Int) {
    /** The app got the action. */
    DONE(0),

    /** The action opens a screen, which a phone doesn't let happen from the background: the phone shows a notification that opens it (D56). */
    OPEN_ON_PHONE(1),

    /** The notification is gone or changed meanwhile, or the app took the action back. */
    GONE(2),
    FAILED(3),
}

/**
 * The user's ready replies, in their order (the phone app's "Szybkie odpowiedzi"): the whole list, at the start of a
 * session and after every change. The watch offers them for any reply that takes free text.
 */
@Serializable
data class QuickReplies(@ProtoNumber(1) val replies: List<String> = emptyList()) : Message

/**
 * Do Not Disturb on one device, for the other to follow (LOGIKA-3 §7): whether it is on now and when that last
 * changed there (wall-clock milliseconds; the watch takes its time from the phone). Sent by both at the start of a
 * session and after every change; the newer change wins. Only the current state travels, schedules stay where they are.
 */
@Serializable
data class DndState(@ProtoNumber(1) val on: Boolean = false, @ProtoNumber(2) @ProtoType(ProtoIntegerType.SIGNED) val changedAt: Long = 0) : Message

/** What one notification may carry: a frame holds 64 KiB, and a watch shows little. */
object NotificationLimits {
    /** How many the watch shows: Android allows a package 25 notifications, one is left free. The phone sends its newest. */
    const val SHOWN = 24
    const val ICON_PX = 48

    /** A picture's longer side: the watch's screen. */
    const val PICTURE_PX = 416
    const val AVATAR_PX = 96

    /** A key longer than this isn't sent at all: it can't be cut. */
    const val KEY = 500

    /** Names and labels: the app's name, the group, the sort key, the category. */
    const val NAME = 200
    const val TITLE = 200
    const val TEXT = 500
    const val BIG_TEXT = 4000
    const val MESSAGES = 10
    const val MESSAGE_TEXT = 1000

    /** Android shows three actions; an app may add more. */
    const val ACTIONS = 5
    const val ACTION_TITLE = 50
    const val CHOICES = 5

    /** One of an app's suggestions: with the other limits a notification stays inside a frame whatever its letters. */
    const val CHOICE = 200

    /** A reply's text, a suggestion or what the user typed; a quick reply is shorter (the phone app's 40). */
    const val REPLY = 1000
    const val QUICK_REPLIES = 50
}

// ---- Media (service 6): what the phone plays, controlled from the watch (LOGIKA-4 §2) ----

/**
 * The watch's switch "Sterowanie muzyką": sent after Hello and when it changes. Wanted, the phone answers with its
 * [MediaState] and sends one at every change; not wanted, it sends nothing more.
 */
@Serializable
data class MediaWanted(@ProtoNumber(1) val wanted: Boolean) : Message

/**
 * What the phone plays now, whole, at every change: the one media session the phone chose (the one playing; of
 * several, the one that started last; of none, the one that played last). [state] [MediaPlayback.NONE]: nothing to
 * control, and the other fields say nothing.
 *
 * [position] is where the playback is as this message leaves; the watch counts on from when it arrives, by [speed].
 */
@Serializable
data class MediaState(
    /** One of [MediaPlayback]'s codes. */
    @ProtoNumber(1) val state: Int = 0,
    @ProtoNumber(2) val packageName: String? = null,
    @ProtoNumber(3) val appName: String? = null,
    /** The app icon's SHA-256, as a notification's: asked for with [IconRequest]. */
    @ProtoNumber(4) val iconHash: String? = null,
    @ProtoNumber(5) val title: String? = null,
    @ProtoNumber(6) val artist: String? = null,
    @ProtoNumber(7) val album: String? = null,
    /** Milliseconds; 0 when the length isn't known (a live stream). */
    @ProtoNumber(8) val duration: Long = 0,
    /** The cover's SHA-256 in hexadecimal: a [Blob] the watch asks for when it doesn't have it. */
    @ProtoNumber(9) val coverHash: String? = null,
    @ProtoNumber(10) val position: Long = 0,
    @ProtoNumber(11) val speed: Float = 1f,
    @ProtoNumber(12) val canPlay: Boolean = false,
    @ProtoNumber(13) val canPause: Boolean = false,
    @ProtoNumber(14) val canPrevious: Boolean = false,
    @ProtoNumber(15) val canNext: Boolean = false,
    @ProtoNumber(16) val volume: Int = 0,
    /** 0: the volume can't be changed from here. */
    @ProtoNumber(17) val volumeMax: Int = 0,
    /**
     * How long ago the playback stopped, in milliseconds, for a state that isn't playing: the watch shows a paused
     * session only for a while, counted from the pause and not from when it heard of it.
     */
    @ProtoNumber(18) val pausedFor: Long = 0,
) : Message {
    val playback: MediaPlayback get() = MediaPlayback.entries.firstOrNull { it.code == state } ?: MediaPlayback.NONE
}

enum class MediaPlayback(val code: Int) { NONE(0), PLAYING(1), PAUSED(2), BUFFERING(3) }

/** The watch controls the phone's playback: one of [MediaAction]'s codes; [steps] of volume for [MediaAction.VOLUME], up or down. */
@Serializable
data class MediaCommand(@ProtoNumber(1) val action: Int, @ProtoNumber(2) @ProtoType(ProtoIntegerType.SIGNED) val steps: Int = 0) : Message {
    val mediaAction: MediaAction? get() = MediaAction.entries.firstOrNull { it.code == action }
}

enum class MediaAction(val code: Int) { PLAY(1), PAUSE(2), PREVIOUS(3), NEXT(4), VOLUME(5) }

object MediaLimits {
    const val TEXT = 200

    /** The cover as the watch gets it: its screen's size, square. */
    const val COVER_PX = 416
}

// ---- Blobs (service 7): data larger than a frame, named by its SHA-256 (LOGIKA-4 §2) ----

/**
 * The receiver doesn't have the data named [hash] (a cover) and asks for it. Data of no bytes is never asked for and
 * never sent: its name ([BlobAssembler.EMPTY]) says all there is of it – a list with nothing in it is named so.
 */
@Serializable
data class BlobRequest(@ProtoNumber(1) val hash: String) : Message

/**
 * A piece of the data named [hash]: [data] belongs at [offset] of [total] bytes. The pieces come in order; the
 * receiver checks the whole against the hash. A sender that no longer has the data answers with [total] 0.
 */
@Serializable
class BlobChunk(
    @ProtoNumber(1) val hash: String,
    @ProtoNumber(2) val total: Int = 0,
    @ProtoNumber(3) val offset: Int = 0,
    @ProtoNumber(4) val data: ByteArray = ByteArray(0),
) : Message

object BlobLimits {
    /** A piece: well inside a frame's 64 KiB with the frame's own fields. */
    const val CHUNK = 32 * 1024

    /** The largest data sent at all. */
    const val MAX = 1024 * 1024
}

/**
 * Puts [BlobChunk]s together: one piece of data at a time for each hash, in order, checked against its hash when
 * whole. Holds what came, never what a piece says is to come, and no more than [IN_PROGRESS] unfinished ones – the
 * one begun longest ago gives way (review: a peer that begins and never ends). Not thread-safe: its owner calls it
 * from one place.
 */
class BlobAssembler {
    // In the order they began
    private val parts = LinkedHashMap<String, java.io.ByteArrayOutputStream>()

    /** The whole data when [chunk] completes it; null while more is to come, and for anything that doesn't fit (dropped). */
    fun add(chunk: BlobChunk): ByteArray? {
        if (chunk.total <= 0 || chunk.total > BlobLimits.MAX || chunk.offset < 0 || chunk.data.isEmpty()) {
            parts.remove(chunk.hash)
            return null
        }
        val buffer = if (chunk.offset == 0) {
            parts.remove(chunk.hash)
            while (parts.size >= IN_PROGRESS) parts.remove(parts.keys.first())
            java.io.ByteArrayOutputStream(minOf(chunk.total, BlobLimits.CHUNK)).also { parts[chunk.hash] = it }
        } else {
            parts[chunk.hash] ?: return null
        }
        if (buffer.size() != chunk.offset || chunk.offset + chunk.data.size > chunk.total) {
            parts.remove(chunk.hash)
            return null
        }
        buffer.write(chunk.data)
        if (buffer.size() < chunk.total) return null
        parts.remove(chunk.hash)
        val whole = buffer.toByteArray()
        return whole.takeIf { hash(it) == chunk.hash }
    }

    fun clear() = parts.clear()

    companion object {
        /** Unfinished ones held at a time: a sender sends one after another, so a few are plenty. */
        const val IN_PROGRESS = 8

        /** [data] as the pieces to send, in order. */
        fun split(hash: String, data: ByteArray): List<BlobChunk> =
            (data.indices step BlobLimits.CHUNK).map { offset -> BlobChunk(hash, data.size, offset, data.copyOfRange(offset, minOf(data.size, offset + BlobLimits.CHUNK))) }

        fun hash(data: ByteArray): String = java.security.MessageDigest.getInstance("SHA-256").digest(data).joinToString("") { "%02x".format(it) }

        private val HASH = Regex("[0-9a-f]{64}")

        /** Whether [text] can be a [hash]: what the other side names becomes a file's name here. */
        fun isHash(text: String): Boolean = HASH.matches(text)

        /** The name of no data at all: whoever holds this name has the data, without asking. */
        val EMPTY: String = hash(ByteArray(0))
    }
}

// ---- Faces (service 8): the watch's faces, kept on the watch (LOGIKA-5 §8) ----

/**
 * The watch's faces, whole, whenever anything about them changes: every face installed, which of them is on the
 * watch and how it fares. A face's picture is asked for by its hash ([BlobRequest]).
 */
@Serializable
data class FacesState(
    @ProtoNumber(1) val faces: List<WatchFace> = emptyList(),
    /** The [WatchFace.id] of the face on the watch. */
    @ProtoNumber(2) val current: String = "",
    /** One of [FacePhase]'s codes, of the current face. */
    @ProtoNumber(3) val phase: Int = 0,
    /**
     * How many of the phone's choices among the faces ([SetFace], [SetFaceVisible]) the watch has taken in this
     * session: the phone counts what it sent, and a choice is answered by the first state that counts it – a state
     * the watch sent for a reason of its own in between isn't taken for the answer (review).
     */
    @ProtoNumber(4) val answered: Int = 0,
) : Message {
    val facePhase: FacePhase get() = FacePhase.entries.firstOrNull { it.code == phase } ?: FacePhase.UNKNOWN
}

@Serializable
data class WatchFace(
    /** The watch's own name for the face, to give back in [SetFace]; nothing the phone reads. */
    @ProtoNumber(1) val id: String,
    /** The face's name, in the watch's language. */
    @ProtoNumber(2) val name: String = "",
    @ProtoNumber(3) val pictureHash: String? = null,
    /** Shown in the watch's own picker (the current face always is, whatever this says). */
    @ProtoNumber(4) val visible: Boolean = true,
    /** The face has settings of its own to edit. */
    @ProtoNumber(5) val editable: Boolean = false,
    /** The face didn't start when it was last chosen; it can be chosen again. */
    @ProtoNumber(6) val failed: Boolean = false,
    /** The system's own face: always there, the one the watch draws when another doesn't start. */
    @ProtoNumber(7) val system: Boolean = false,
)

enum class FacePhase(val code: Int) {
    UNKNOWN(0),
    RUNNING(1),

    /** The watch is starting the face. */
    STARTING(2),

    /** The face doesn't start: the watch shows its own face in its place. */
    FAILED(3),
}

/** The phone makes a face the current one; the watch answers with the [FacesState] as it is, and with another as the face starts. */
@Serializable
data class SetFace(@ProtoNumber(1) val id: String) : Message

/** The phone shows a face in the watch's picker or hides it; answered with a [FacesState]. */
@Serializable
data class SetFaceVisible(@ProtoNumber(1) val id: String, @ProtoNumber(2) val visible: Boolean = false) : Message

// ---- Faces: editing the face on the watch (LOGIKA-5 §10) ----

/**
 * The phone asks for a face's settings, and follows them for the rest of the session: the watch answers with a
 * [FaceStyle] and sends another whenever they change (set from the phone, or in the face's own editor on the watch).
 */
@Serializable
data class FaceStyleRequest(@ProtoNumber(1) val id: String) : Message

/**
 * A face's settings and their values. Only the face on the watch says what it has ([schemaHash], a [FaceSchema] to
 * ask for by its hash); for any other face, and for one with nothing to edit, there is none.
 */
@Serializable
data class FaceStyle(
    @ProtoNumber(1) val id: String,
    @ProtoNumber(2) val schemaHash: String? = null,
    @ProtoNumber(3) val values: List<StyleValue> = emptyList(),
    /** How many [SetFaceStyle] of this session the watch has taken: the phone counts what it sent, as with [FacesState.answered]. */
    @ProtoNumber(4) val answered: Int = 0,
) : Message

/** The phone changes settings of the face on the watch: applied at once, kept as the face's style; answered with a [FaceStyle]. */
@Serializable
data class SetFaceStyle(@ProtoNumber(1) val id: String, @ProtoNumber(2) val values: List<StyleValue> = emptyList()) : Message

/**
 * The phone asks for a picture of the face on the watch with [values] in place of its own, nothing applied: how an
 * option would look. [token] comes back in the [FacePreview], which names the picture to ask for.
 */
@Serializable
data class FacePreviewRequest(@ProtoNumber(1) val id: String, @ProtoNumber(2) val values: List<StyleValue> = emptyList(), @ProtoNumber(3) val token: Int = 0) : Message

/** The picture asked for with [token]; without a [pictureHash] the watch couldn't draw it. */
@Serializable
data class FacePreview(@ProtoNumber(1) val id: String, @ProtoNumber(2) val token: Int = 0, @ProtoNumber(3) val pictureHash: String? = null) : Message

/**
 * One setting's value: of [option] (the chosen option's id, as the watch writes it), [bool], [long] and [double]
 * the one its kind has.
 */
@Serializable
data class StyleValue(
    @ProtoNumber(1) val setting: String,
    @ProtoNumber(2) val option: String? = null,
    @ProtoNumber(3) val bool: Boolean? = null,
    @ProtoNumber(4) @ProtoType(ProtoIntegerType.SIGNED) val long: Long? = null,
    @ProtoNumber(5) val double: Double? = null,
)

/**
 * The phone asks for the styles the watch keeps for its faces – of every face a person has changed, not only the one
 * on the watch –, for a backup of the watch (faces SPEC §8). [token] comes back in the [KeptStyles] that answer it.
 */
@Serializable
data class KeptStylesRequest(@ProtoNumber(1) val token: Int = 0) : Message

/**
 * The styles the watch keeps for its faces, as a blob to ask for by its [hash] (a [KeptStyleSet]: together they may
 * be more than a frame holds); none when the watch can't say them now, or not all of them as the link carries them –
 * a backup then says nothing of styles, rather than less than there is. Sent for a [KeptStylesRequest] and after
 * every [SetKeptStyle].
 */
@Serializable
data class KeptStyles(
    @ProtoNumber(1) val hash: String? = null,
    /** How many [SetKeptStyle] of this session the watch has taken: the phone counts what it sent, as with [FaceStyle.answered]. */
    @ProtoNumber(2) val answered: Int = 0,
    /** The last [KeptStylesRequest.token] of this session. */
    @ProtoNumber(3) val token: Int = 0,
) : Message

/**
 * The phone gives the style the watch keeps for a face, as a restored backup has it: the face on the watch takes it
 * at once, any other when it is next chosen. Without [values] the watch keeps none for the face: its own choices
 * again. Answered with a [KeptStyles].
 */
@Serializable
data class SetKeptStyle(@ProtoNumber(1) val id: String, @ProtoNumber(2) val values: List<KeptValue> = emptyList()) : Message

/** One setting's value as a face holds it: its bytes in hexadecimal, lower case. What they mean only the face's own settings say. */
@Serializable
data class KeptValue(@ProtoNumber(1) val setting: String, @ProtoNumber(2) val value: String = "")

/** The style a watch keeps for the face [id]: every setting the face has given a value, whether a person can change it or not. */
@Serializable
data class KeptStyle(@ProtoNumber(1) val id: String, @ProtoNumber(2) val values: List<KeptValue> = emptyList()) {
    /**
     * Whether the link carries this style whole, as a [SetKeptStyle] within a frame: a face's id, each setting once,
     * values that are bytes written out, no more of them than [FaceLimits] allows. A style that isn't is never sent
     * in part – a face would come back with some of its settings and the others gone.
     */
    val carried: Boolean
        get() = id.isNotEmpty() && id.length <= FaceLimits.TEXT &&
            values.size <= FaceLimits.KEPT_VALUES &&
            values.all { it.setting.isNotEmpty() && it.setting.length <= FaceLimits.TEXT && it.value.length <= FaceLimits.KEPT_VALUE && KEPT_HEX.matches(it.value) } &&
            values.distinctBy { it.setting }.size == values.size &&
            values.sumOf { it.setting.encodeToByteArray().size + it.value.length } <= FaceLimits.KEPT_BYTES
}

/** Bytes written out: pairs of hexadecimal digits, lower case; none is no bytes. */
private val KEPT_HEX = Regex("([0-9a-f]{2})*")

/** The styles a watch keeps for its faces, sent as a blob named by its hash ([KeptStyles.hash]). */
@Serializable
data class KeptStyleSet(@ProtoNumber(1) val styles: List<KeptStyle> = emptyList()) {
    fun encode(): ByteArray = Codec.protoBuf.encodeToByteArray(serializer(), this)

    companion object {
        /** The styles in [bytes], or null for anything that isn't a set of them. */
        fun decode(bytes: ByteArray): KeptStyleSet? = try {
            Codec.protoBuf.decodeFromByteArray(serializer(), bytes)
        } catch (e: kotlinx.serialization.SerializationException) {
            null
        } catch (e: IllegalArgumentException) {
            null
        } catch (e: IndexOutOfBoundsException) {
            null
        }
    }
}

/** A face's settings, sent as a blob named by its hash ([FaceStyle.schemaHash]): asked for once, not with every value. */
@Serializable
data class FaceSchema(@ProtoNumber(1) val settings: List<StyleSetting> = emptyList()) {
    fun encode(): ByteArray = Codec.protoBuf.encodeToByteArray(serializer(), this)

    companion object {
        /** The settings in [bytes], or null for anything that isn't one. */
        fun decode(bytes: ByteArray): FaceSchema? = try {
            Codec.protoBuf.decodeFromByteArray(serializer(), bytes)
        } catch (e: kotlinx.serialization.SerializationException) {
            null
        } catch (e: IllegalArgumentException) {
            null
        } catch (e: IndexOutOfBoundsException) {
            null
        }
    }
}

/**
 * One setting of a face: its [name] and [description] are the face's own words, in the watch's language. [kind]: one
 * of [StyleKind]'s codes; [options] for one of a list, the range for a number. A setting with a parent belongs to an
 * option of another setting and counts only while that option is the chosen one.
 */
@Serializable
data class StyleSetting(
    @ProtoNumber(1) val id: String,
    @ProtoNumber(2) val name: String = "",
    @ProtoNumber(3) val description: String = "",
    @ProtoNumber(4) val iconHash: String? = null,
    @ProtoNumber(5) val kind: Int = 0,
    @ProtoNumber(6) val options: List<StyleOption> = emptyList(),
    @ProtoNumber(7) @ProtoType(ProtoIntegerType.SIGNED) val longMin: Long = 0,
    @ProtoNumber(8) @ProtoType(ProtoIntegerType.SIGNED) val longMax: Long = 0,
    @ProtoNumber(9) val doubleMin: Double = 0.0,
    @ProtoNumber(10) val doubleMax: Double = 0.0,
    @ProtoNumber(11) val parentSetting: String? = null,
    @ProtoNumber(12) val parentOption: String? = null,
) {
    val styleKind: StyleKind get() = StyleKind.entries.firstOrNull { it.code == kind } ?: StyleKind.UNKNOWN
}

@Serializable
data class StyleOption(@ProtoNumber(1) val id: String, @ProtoNumber(2) val name: String = "", @ProtoNumber(3) val iconHash: String? = null)

enum class StyleKind(val code: Int) { UNKNOWN(0), LIST(1), BOOLEAN(2), LONG_RANGE(3), DOUBLE_RANGE(4) }

object FaceLimits {
    /** Faces in a state: far more than a watch holds, and the state stays well inside a frame. */
    const val FACES = 64
    const val TEXT = 200

    /** A face's settings, and the options of one: more than any face has, and the values of all stay inside a frame. */
    const val SETTINGS = 32
    const val OPTIONS = 64

    /**
     * A kept style ([KeptStyle]): the values a face may hold – also those no person changes, hence more than
     * [SETTINGS] –, a value's bytes written out (the faces' library lets an option's id be 1024 bytes), and all of a
     * face's ids and values together, so that its style stays inside a frame.
     */
    const val KEPT_VALUES = 64
    const val KEPT_VALUE = 2048
    const val KEPT_BYTES = 48 * 1024
}

// ---- Health (service 9): what the watch measured, for the phone to hand on (health LOGIKA §29) ----

/**
 * The kinds of health data a phone writes down, as bits ([HealthWanted.kinds], [HealthTaken.kinds]): it may be
 * allowed one and not another. A quarter of an hour travels whole whatever the phone takes of it.
 */
object HealthKinds {
    /** Steps and the way they made. */
    const val STEPS = 1

    /** The energy spent on them: active energy, without what the body spends at rest. */
    const val ENERGY = 2

    /** The heart rate: its measurements ([HealthHeart]) and the days' resting one ([HealthResting]). */
    const val HEART = 4

    /** Workouts ([WorkoutData]), with how high they climbed. */
    const val WORKOUTS = 8

    /** The routes of the workouts measured with GPS: they travel with their workouts, to a phone that may write them. */
    const val ROUTES = 16

    const val ALL = STEPS or ENERGY or HEART or WORKOUTS or ROUTES

    /**
     * The kinds a message names, of those this build knows. A phone that names none is one from before there were
     * kinds to name: it takes [STEPS], which was all there was.
     */
    fun of(named: Int): Int = if (named == 0) STEPS else named and ALL
}

/**
 * The phone can take the watch's health data now – it writes them to Health Connect –, or no longer: said at the
 * session's start and whenever it changes, also when only [kinds] do. The watch sends nothing before it has heard
 * true, and it has a switch of its own to agree with ([OptionKeys.FROM_PHONE_HEALTH]).
 */
@Serializable
data class HealthWanted(
    @ProtoNumber(1) val wanted: Boolean = false,
    /** What the phone writes down of a quarter ([HealthKinds]). A phone that begins to take a kind gets what the watch keeps of it: every quarter once more for a kind of theirs, which what it has of them lacks. */
    @ProtoNumber(2) val kinds: Int = 0,
) : Message

/**
 * Quarters of an hour of steps that are over, the oldest first: those the phone hasn't taken yet, and those it took
 * with other sums – a quarter is sent again when steps were added to it late. The heart rate goes in the same
 * message, to a phone that takes it ([HealthKinds.HEART]): one message for a quarter of an hour, whatever there is to
 * tell of it. One such message waits for its [HealthTaken] before the next is sent; [more] says that others follow it.
 */
@Serializable
data class HealthSegments(
    /** Given back in [HealthTaken]. */
    @ProtoNumber(1) val token: Int,
    @ProtoNumber(2) val segments: List<HealthSegment> = emptyList(),
    @ProtoNumber(3) val more: Boolean = false,
    /** Measurements of the heart rate the phone hasn't got, the oldest first. */
    @ProtoNumber(4) val heart: List<HealthHeart> = emptyList(),
    /** Days whose resting heart rate the phone hasn't got as it is now, the oldest first. */
    @ProtoNumber(5) val resting: List<HealthResting> = emptyList(),
) : Message {
    companion object {
        /** A segment's length. */
        const val MINUTES = 15L

        /** The most segments in one message, about two days of them, and the most of [heart] and of [resting]: far inside a frame. */
        const val MAX = 200
    }
}

@Serializable
data class HealthSegment(
    /** The quarter's first minute: minutes since 1970, UTC. */
    @ProtoNumber(1) val start: Long,
    @ProtoNumber(2) val steps: Int = 0,
    /** The way those steps made, in millimetres. */
    @ProtoNumber(3) val distance: Long = 0,
    /** The active energy spent on them, in calories (a thousandth of a kilocalorie). */
    @ProtoNumber(4) val energy: Long = 0,
    /**
     * The quarter in its parts, where a workout began or ended in it: what was made before that moment and what after
     * it, in order; what is in none was empty. The sums above are of all of them – but for the way someone walked in
     * the pauses of a ride, which is in no part: the ride's own ([WorkoutData.distance]) lies over that time.
     */
    @ProtoNumber(5) val parts: List<HealthPart> = emptyList(),
)

/** A stretch of a quarter of an hour, [from] up to [until] in milliseconds from its start, and what of the quarter was made in it, as [HealthSegment] tells it. */
@Serializable
data class HealthPart(
    @ProtoNumber(1) val from: Int = 0,
    @ProtoNumber(2) val until: Int = 0,
    @ProtoNumber(3) val steps: Int = 0,
    @ProtoNumber(4) val distance: Long = 0,
    @ProtoNumber(5) val energy: Long = 0,
)

/** One measurement of the heart rate: when, in seconds since 1970 (UTC), and the beats a minute. */
@Serializable
data class HealthHeart(
    @ProtoNumber(1) val at: Long,
    @ProtoNumber(2) val bpm: Int = 0,
)

/**
 * A day's resting heart rate as the watch has it now, in beats a minute: the day under way has one too, and it is
 * sent again when it changes. The day as a date – days since 1970 – by the watch's own time zone.
 */
@Serializable
data class HealthResting(
    @ProtoNumber(1) val day: Long,
    @ProtoNumber(2) val bpm: Int = 0,
)

/**
 * The phone's answer to [HealthSegments]: how many of its segments, counted from the first, the watch is to count as
 * taken – written down, or of no use to anyone (a quarter that can't be one). The rest wait on the watch: none taken
 * when the phone couldn't write at all, fewer than sent when one of them can't be written yet (a quarter that begins
 * after the phone's own time: the watch's clock is ahead). The same of its measurements of the heart rate and of its
 * days' resting ones.
 */
@Serializable
data class HealthTaken(
    @ProtoNumber(1) val token: Int,
    @ProtoNumber(2) val taken: Int = 0,
    /** What the phone wrote down of those it took ([HealthKinds]): what it was allowed when it wrote, which may be another thing than it last said in [HealthWanted]. */
    @ProtoNumber(3) val kinds: Int = 0,
    @ProtoNumber(4) val heart: Int = 0,
    @ProtoNumber(5) val resting: Int = 0,
) : Message

/**
 * A workout that is over, for a phone that takes them ([HealthKinds.WORKOUTS]): all of it is the blob named [hash]
 * ([WorkoutData]), which the phone asks for ([BlobRequest]) – with its route it can be more than a frame holds. One
 * at a time, and none while [HealthSegments] wait for their answer; answered with [HealthWorkoutTaken].
 */
@Serializable
data class HealthWorkout(
    /** Given back in [HealthWorkoutTaken]. */
    @ProtoNumber(1) val token: Int,
    @ProtoNumber(2) val hash: String = "",
) : Message

/** The phone's answer to [HealthWorkout]: whether the watch is to count it as taken – written down, or of no use to anyone. */
@Serializable
data class HealthWorkoutTaken(
    @ProtoNumber(1) val token: Int,
    @ProtoNumber(2) val taken: Boolean = false,
    /** What the phone was allowed when it wrote, as [HealthTaken.kinds]. */
    @ProtoNumber(3) val kinds: Int = 0,
) : Message

/** A stretch of a workout, in milliseconds from its start: [from] up to [until]. */
@Serializable
data class WorkoutStretch(@ProtoNumber(1) val from: Long = 0, @ProtoNumber(2) val until: Long = 0)

/**
 * A workout as it travels: a blob of its own ([HealthWorkout]). Its times are in milliseconds, [start] and [end]
 * since 1970, the others from the start. What it was on foot – the steps, their way – and its active energy are in the
 * quarters of an hour ([HealthSegment]), and here only what isn't.
 */
@Serializable
data class WorkoutData(
    /** The kind's key, the watch's own ("walk", "bike", …): one the phone doesn't know is a workout of another kind. */
    @ProtoNumber(1) val kind: String = "",
    @ProtoNumber(2) val start: Long = 0,
    @ProtoNumber(3) val end: Long = 0,
    @ProtoNumber(4) val pauses: List<WorkoutStretch> = emptyList(),
    /** The sets of a strength training. The time between them is the workout's as well (owner's D180). */
    @ProtoNumber(5) val sets: List<WorkoutStretch> = emptyList(),
    /** The way in millimetres that something carried whoever trained – a bicycle, a horse, skates; 0 for a way on foot. */
    @ProtoNumber(6) val distance: Long = 0,
    /** How high it climbed, in millimetres, and how many floors that is; 0: not told. */
    @ProtoNumber(7) val climbed: Long = 0,
    @ProtoNumber(8) val floors: Int = 0,
    @ProtoNumber(9) val heart: WorkoutBeats = WorkoutBeats(),
    @ProtoNumber(10) val route: WorkoutRoute = WorkoutRoute(),
) {
    fun encode(): ByteArray = Codec.protoBuf.encodeToByteArray(serializer(), this)

    /**
     * Encoded so that it can be sent: a workout of more than [BlobLimits.MAX] – some twenty hours with GPS – leaves
     * out every other reading and position, until it is small enough.
     */
    fun encodeToSend(): ByteArray {
        var data = this
        while (true) {
            val bytes = data.encode()
            if (bytes.size <= BlobLimits.MAX || data.heart.size + data.route.size < 2) return bytes
            data = data.copy(heart = data.heart.halved(), route = data.route.halved())
        }
    }

    companion object {
        /** The workout in [bytes], or null for anything that isn't one. */
        fun decode(bytes: ByteArray): WorkoutData? = try {
            Codec.protoBuf.decodeFromByteArray(serializer(), bytes).takeIf { it.heart.sound && it.route.sound }
        } catch (e: kotlinx.serialization.SerializationException) {
            null
        } catch (e: IllegalArgumentException) {
            null
        } catch (e: IndexOutOfBoundsException) {
            null
        }
    }
}

/**
 * The heart rate of a workout, a reading a second: when – [after] the one before it, the first after the workout's
 * start, in milliseconds – and the beats a minute, side by side.
 */
@Serializable
data class WorkoutBeats(
    @ProtoNumber(1) @ProtoPacked val after: List<Int> = emptyList(),
    @ProtoNumber(2) @ProtoPacked val bpm: List<Int> = emptyList(),
) {
    val size: Int get() = after.size
    internal val sound: Boolean get() = bpm.size == after.size

    /** Each reading: its time from the workout's start, and the beats. */
    fun readings(): List<Pair<Long, Int>> {
        var at = 0L
        return after.indices.map { index ->
            at += after[index]
            at to bpm[index]
        }
    }

    internal fun halved(): WorkoutBeats = of(readings().filterIndexed { index, _ -> index % 2 == 0 })

    companion object {
        /** [readings] in order, each with its time from the workout's start. */
        fun of(readings: List<Pair<Long, Int>>): WorkoutBeats {
            var before = 0L
            return WorkoutBeats(readings.map { (at, _) -> (at - before).toInt().also { before = at } }, readings.map { it.second })
        }
    }
}

/** A position of a workout's route: when, in milliseconds from its start, where, in degrees, how high, in metres over the ellipsoid (null: not told), and how exact the place is, in metres. */
data class WorkoutPlace(val at: Long, val latitude: Double, val longitude: Double, val altitude: Double?, val accuracy: Double)

/**
 * A workout's route, position by position, side by side: the times as [WorkoutBeats.after]; the places in
 * ten-millionths of a degree – a centimetre –, each from the one before; the altitudes and how exact the places are
 * in centimetres. What can be below nothing is written as ProtoBuf's signed numbers are ([folded]) – here by hand: in
 * lists the serializer takes no notice of [ProtoIntegerType.SIGNED], and gives every step south ten bytes.
 */
@Serializable
data class WorkoutRoute(
    @ProtoNumber(1) @ProtoPacked val after: List<Int> = emptyList(),
    @ProtoNumber(2) @ProtoPacked val latitude: List<Long> = emptyList(),
    @ProtoNumber(3) @ProtoPacked val longitude: List<Long> = emptyList(),
    /** One more than the altitude folded; 0: the satellites didn't tell it. */
    @ProtoNumber(4) @ProtoPacked val altitude: List<Long> = emptyList(),
    @ProtoNumber(5) @ProtoPacked val accuracy: List<Int> = emptyList(),
) {
    val size: Int get() = after.size
    internal val sound: Boolean get() = latitude.size == size && longitude.size == size && altitude.size == size && accuracy.size == size

    fun places(): List<WorkoutPlace> {
        var at = 0L
        var north = 0L
        var east = 0L
        return after.indices.map { index ->
            at += after[index]
            north += unfolded(latitude[index])
            east += unfolded(longitude[index])
            WorkoutPlace(at, north / DEGREE, east / DEGREE, altitude[index].takeIf { it != 0L }?.let { unfolded(it - 1) / METRE }, accuracy[index] / METRE)
        }
    }

    internal fun halved(): WorkoutRoute = of(places().filterIndexed { index, _ -> index % 2 == 0 })

    companion object {
        private const val DEGREE = 1e7
        private const val METRE = 100.0

        /** 0, −1, 1, −2, 2 … as 0, 1, 2, 3, 4 …: small either side of nothing. */
        private fun folded(value: Long): Long = (value shl 1) xor (value shr 63)

        private fun unfolded(value: Long): Long = (value ushr 1) xor -(value and 1)

        /** [places] in order. */
        fun of(places: List<WorkoutPlace>): WorkoutRoute {
            // Each from where the last one was told to be, not from where it was: what is rounded off doesn't add up
            var before = 0L
            var north = 0L
            var east = 0L
            val after = ArrayList<Int>(places.size)
            val latitude = ArrayList<Long>(places.size)
            val longitude = ArrayList<Long>(places.size)
            for (place in places) {
                after += (place.at - before).toInt()
                before = place.at
                val up = Math.round(place.latitude * DEGREE)
                val right = Math.round(place.longitude * DEGREE)
                latitude += folded(up - north)
                longitude += folded(right - east)
                north = up
                east = right
            }
            return WorkoutRoute(after, latitude, longitude, places.map { place -> place.altitude?.let { folded(Math.round(it * METRE)) + 1 } ?: 0 }, places.map { Math.round(it.accuracy * METRE).toInt() })
        }
    }
}

/**
 * One protocol frame inside the encrypted channel: which service and message type, an id, the id it answers, and
 * the message's own encoding. Several frames travel in one Noise message, each prefixed by its length (varint).
 */
@Serializable
class Frame(
    @ProtoNumber(1) val service: Int,
    @ProtoNumber(2) val type: Int,
    @ProtoNumber(3) val id: Long = 0,
    @ProtoNumber(4) val replyTo: Long = 0,
    @ProtoNumber(5) val body: ByteArray = ByteArray(0),
)

/** The registry of messages: each class with its service and type number. Numbers are never reused. */
object Codec {
    val protoBuf: ProtoBuf = ProtoBuf

    private class Entry<T : Message>(val kind: KClass<T>, val service: Service, val type: Int, val serializer: KSerializer<T>)

    private val entries: List<Entry<out Message>> = listOf(
        entry<Hello>(Service.CORE, 1),
        entry<Goodbye>(Service.CORE, 2),
        entry<Unsupported>(Service.CORE, 3),
        entry<Ping>(Service.CORE, 4),
        entry<Pong>(Service.CORE, 5),
        entry<DeviceState>(Service.DEVICE, 1),
        entry<TimeRequest>(Service.TIME, 1),
        entry<TimeResponse>(Service.TIME, 2),
        entry<TimeChanged>(Service.TIME, 3),
        entry<WatchTimeStatus>(Service.TIME, 4),
        entry<OptionsState>(Service.OPTIONS, 1),
        entry<SetOption>(Service.OPTIONS, 2),
        entry<Forget>(Service.PAIRING, 1),
        entry<NotificationsWanted>(Service.NOTIFICATIONS, 1),
        entry<NotificationSet>(Service.NOTIFICATIONS, 2),
        entry<NotificationPosted>(Service.NOTIFICATIONS, 3),
        entry<NotificationRemoved>(Service.NOTIFICATIONS, 4),
        entry<DismissNotification>(Service.NOTIFICATIONS, 5),
        entry<IconRequest>(Service.NOTIFICATIONS, 6),
        entry<IconData>(Service.NOTIFICATIONS, 7),
        entry<RunAction>(Service.NOTIFICATIONS, 8),
        entry<ActionResult>(Service.NOTIFICATIONS, 9),
        entry<QuickReplies>(Service.NOTIFICATIONS, 10),
        entry<DndState>(Service.NOTIFICATIONS, 11),
        entry<MediaWanted>(Service.MEDIA, 1),
        entry<MediaState>(Service.MEDIA, 2),
        entry<MediaCommand>(Service.MEDIA, 3),
        entry<BlobRequest>(Service.BLOBS, 1),
        entry<BlobChunk>(Service.BLOBS, 2),
        entry<FacesState>(Service.FACES, 1),
        entry<SetFace>(Service.FACES, 2),
        entry<SetFaceVisible>(Service.FACES, 3),
        entry<FaceStyleRequest>(Service.FACES, 4),
        entry<FaceStyle>(Service.FACES, 5),
        entry<SetFaceStyle>(Service.FACES, 6),
        entry<FacePreviewRequest>(Service.FACES, 7),
        entry<FacePreview>(Service.FACES, 8),
        entry<KeptStylesRequest>(Service.FACES, 9),
        entry<KeptStyles>(Service.FACES, 10),
        entry<SetKeptStyle>(Service.FACES, 11),
        entry<HealthWanted>(Service.HEALTH, 1),
        entry<HealthSegments>(Service.HEALTH, 2),
        entry<HealthTaken>(Service.HEALTH, 3),
        entry<HealthWorkout>(Service.HEALTH, 4),
        entry<HealthWorkoutTaken>(Service.HEALTH, 5),
    )

    private inline fun <reified T : Message> entry(service: Service, type: Int) = Entry(T::class, service, type, serializer<T>())

    private val byClass: Map<KClass<out Message>, Entry<out Message>> = entries.associateBy { it.kind }
    private val byNumber = entries.associateBy { it.service.id to it.type }

    fun frame(message: Message, id: Long = 0, replyTo: Long = 0): Frame {
        @Suppress("UNCHECKED_CAST")
        val entry = byClass[message::class] as Entry<Message>? ?: error("Unregistered message ${message::class}")
        return Frame(entry.service.id, entry.type, id, replyTo, protoBuf.encodeToByteArray(entry.serializer, message))
    }

    /** The message in [frame], or null for one this build doesn't know (answer it with [Unsupported]). */
    fun decode(frame: Frame): Message? {
        val entry = byNumber[frame.service to frame.type] ?: return null
        return parse { protoBuf.decodeFromByteArray(entry.serializer, frame.body) }
    }

    /** A message that doesn't parse is the peer's protocol error, one kind of exception for every caller. */
    private inline fun <T> parse(block: () -> T): T = try {
        block()
    } catch (e: kotlinx.serialization.SerializationException) {
        throw MalformedMessage("Bad message", e)
    } catch (e: IllegalArgumentException) {
        throw MalformedMessage("Bad message", e)
    } catch (e: IndexOutOfBoundsException) {
        throw MalformedMessage("Bad message", e)
    }

    // ---- Frames inside one Noise message: varint length, then the frame ----

    fun encodeFrames(frames: List<Frame>): ByteArray {
        val out = java.io.ByteArrayOutputStream()
        for (frame in frames) {
            val bytes = protoBuf.encodeToByteArray(Frame.serializer(), frame)
            writeVarint(out, bytes.size.toLong())
            out.write(bytes)
        }
        return out.toByteArray()
    }

    fun decodeFrames(data: ByteArray): List<Frame> {
        val frames = ArrayList<Frame>()
        var offset = 0
        while (offset < data.size) {
            val (length, next) = readVarint(data, offset)
            if (length < 0 || length > data.size - next) throw MalformedMessage("Frame length out of range")
            frames += parse { protoBuf.decodeFromByteArray(Frame.serializer(), data.copyOfRange(next, next + length.toInt())) }
            offset = next + length.toInt()
        }
        return frames
    }

    internal fun writeVarint(out: java.io.ByteArrayOutputStream, value: Long) {
        var v = value
        while (v and 0x7FL.inv() != 0L) {
            out.write(((v and 0x7F) or 0x80).toInt())
            v = v ushr 7
        }
        out.write(v.toInt())
    }

    internal fun readVarint(data: ByteArray, start: Int): Pair<Long, Int> {
        var result = 0L
        var shift = 0
        var offset = start
        while (true) {
            if (offset >= data.size || shift > 28) throw MalformedMessage("Bad varint")
            val b = data[offset++].toInt() and 0xFF
            result = result or ((b and 0x7F).toLong() shl shift)
            if (b and 0x80 == 0) return result to offset
            shift += 7
        }
    }
}

/** A message that doesn't parse: a protocol error from the peer. */
class MalformedMessage(message: String, cause: Throwable? = null) : Exception(message, cause)
