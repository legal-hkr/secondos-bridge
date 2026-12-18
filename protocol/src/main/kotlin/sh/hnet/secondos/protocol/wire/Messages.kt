package sh.hnet.secondos.protocol.wire

import kotlinx.serialization.KSerializer
import kotlinx.serialization.Serializable
import kotlinx.serialization.protobuf.ProtoBuf
import kotlinx.serialization.protobuf.ProtoIntegerType
import kotlinx.serialization.protobuf.ProtoNumber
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
    /** False: the phone shows it but can't change it (the watch's own switches). */
    @ProtoNumber(5) val writable: Boolean = true,
)

/** The phone changes an option; the watch applies it and sends a new [OptionsState]. */
@Serializable
data class SetOption(
    @ProtoNumber(1) val key: String,
    @ProtoNumber(2) val boolValue: Boolean? = null,
    @ProtoNumber(3) val stringValue: String? = null,
) : Message

object OptionKeys {
    const val WRIST_RAISE = "wrist_raise"
    const val TAP_TO_WAKE = "tap_to_wake"
    const val ALWAYS_ON = "always_on"
    const val MEDIA_AUTO_SHOW = "media_auto_show"
    const val WATCH_NAME = "watch_name"

    // The watch's switches of what it takes from the phone (Settings S23), read-only on the phone.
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

/** One message of a conversation (`MessagingStyle`). [sender] absent: the phone's user. */
@Serializable
data class PhoneMessage(
    @ProtoNumber(1) val sender: String? = null,
    @ProtoNumber(2) val text: String,
    @ProtoNumber(3) @ProtoType(ProtoIntegerType.SIGNED) val time: Long = 0,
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
