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
