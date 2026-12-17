package sh.hnet.secondos.protocol.pairing

import sh.hnet.secondos.protocol.crypto.Suite
import java.security.SecureRandom
import java.util.UUID

/** The Bluetooth identifiers of the bridge (LOGIKA-2 §3, §4). Random UUIDs of our own; never changed. */
object BridgeUuids {
    /** The bridge's GATT service, and the service data's UUID in its advertising. */
    val SERVICE: UUID = UUID.fromString("8e0b1d86-9927-41e8-b2cb-4b4e6737e059")

    /** The start characteristic: the core version and the L2CAP channel's PSM. */
    val START: UUID = UUID.fromString("86ac14b5-5db7-4117-8752-60ea028fa0e3")
}

/** The watch's advertising service data (LOGIKA-2 §3): one mode byte, and in pairing mode the QR code's tag. */
class AdvertData(val pairing: Boolean, val tag: ByteArray?) {
    init {
        require(!pairing || tag?.size == QrPayload.TAG_SIZE) { "Pairing mode carries the tag" }
        require(pairing || tag == null) { "Only pairing mode carries a tag" }
    }

    fun encode(): ByteArray = if (pairing) byteArrayOf(MODE_PAIRING) + tag!! else byteArrayOf(MODE_PAIRED)

    companion object {
        const val MODE_PAIRED: Byte = 0
        const val MODE_PAIRING: Byte = 1

        fun decode(data: ByteArray): AdvertData? = when {
            data.size == 1 && data[0] == MODE_PAIRED -> AdvertData(false, null)
            data.size == 1 + QrPayload.TAG_SIZE && data[0] == MODE_PAIRING -> AdvertData(true, data.copyOfRange(1, data.size))
            else -> null
        }

        /** The scan filter's data and mask for a QR code's watch: pairing mode with this tag. */
        fun filterForTag(tag: ByteArray): Pair<ByteArray, ByteArray> = AdvertData(true, tag).encode() to ByteArray(1 + QrPayload.TAG_SIZE) { 0xFF.toByte() }

        /** The scan filter's data and mask for a typed code: any watch in pairing mode. */
        fun filterForPairing(): Pair<ByteArray, ByteArray> = ByteArray(1 + QrPayload.TAG_SIZE).also { it[0] = MODE_PAIRING } to ByteArray(1 + QrPayload.TAG_SIZE).also { it[0] = 0xFF.toByte() }
    }
}

/** The start characteristic's value: the core version and the PSM, little-endian (LOGIKA-2 §4). */
class StartInfo(val coreVersion: Int, val psm: Int) {
    fun encode(): ByteArray = byteArrayOf(coreVersion.toByte(), psm.toByte(), (psm ushr 8).toByte())

    companion object {
        fun decode(data: ByteArray): StartInfo? =
            if (data.size < 3) null else StartInfo(data[0].toInt() and 0xFF, (data[1].toInt() and 0xFF) or ((data[2].toInt() and 0xFF) shl 8))
    }
}

/**
 * The QR code's content (LOGIKA-2 §3): `SECONDOS:` and the Base32 of 63 bytes – the format's magic, the core
 * version, the protocol range, the pairing tag, the bridge's X25519 public key and a one-time secret. Base32's
 * capitals and digits fit the QR alphanumeric mode, which keeps the code at version 5 (37 × 37 modules).
 */
class QrPayload(
    val coreVersion: Int,
    val protocolMin: Int,
    val protocolMax: Int,
    val tag: ByteArray,
    val watchPublicKey: ByteArray,
    val secret: ByteArray,
) {
    init {
        require(tag.size == TAG_SIZE && watchPublicKey.size == KEY_SIZE && secret.size == SECRET_SIZE)
        require(coreVersion in 0..255 && protocolMin in 0..255 && protocolMax in 0..255)
    }

    fun encode(): String {
        val bytes = MAGIC + byteArrayOf(coreVersion.toByte(), protocolMin.toByte(), protocolMax.toByte()) + tag + watchPublicKey + secret
        return PREFIX + Base32.encode(bytes)
    }

    /** The Noise IKpsk2 pre-shared key, from the secret: both sides derive it the same way. */
    fun psk(): ByteArray = Suite.hkdf(secret, "SecondOS QR", "Noise psk")

    companion object {
        const val PREFIX = "SECONDOS:"
        const val TAG_SIZE = 8
        const val KEY_SIZE = 32
        const val SECRET_SIZE = 16
        private val MAGIC = "SOS1".encodeToByteArray()
        private const val SIZE = 4 + 3 + TAG_SIZE + KEY_SIZE + SECRET_SIZE

        /** A new code's payload: a fresh tag and secret for the watch's current key. */
        fun create(watchPublicKey: ByteArray, coreVersion: Int, protocolMin: Int, protocolMax: Int, random: SecureRandom) =
            QrPayload(coreVersion, protocolMin, protocolMax, ByteArray(TAG_SIZE).also(random::nextBytes), watchPublicKey, ByteArray(SECRET_SIZE).also(random::nextBytes))

        /** The payload of a scanned text, or null for anything that isn't a SecondOS code. */
        fun decode(text: String): QrPayload? {
            if (!text.startsWith(PREFIX)) return null
            val bytes = Base32.decode(text.substring(PREFIX.length)) ?: return null
            if (bytes.size != SIZE || !bytes.copyOfRange(0, 4).contentEquals(MAGIC)) return null
            var o = 7
            fun take(n: Int) = bytes.copyOfRange(o, o + n).also { o += n }
            return QrPayload(bytes[4].toInt() and 0xFF, bytes[5].toInt() and 0xFF, bytes[6].toInt() and 0xFF, take(TAG_SIZE), take(KEY_SIZE), take(SECRET_SIZE))
        }
    }
}

/** The typed pairing code (LOGIKA-2 §3): [LENGTH] random digits, shown and typed in groups of three. */
object NumericCode {
    const val LENGTH = 9

    fun generate(random: SecureRandom): String = buildString { repeat(LENGTH) { append(random.nextInt(10)) } }

    fun isValid(code: String): Boolean = code.length == LENGTH && code.all { it in '0'..'9' }

    /** Groups of three from the start; a last group of one joins the one before (SPEC §4.3): "482 913 075". */
    fun group(digits: String): String {
        val groups = digits.chunked(3).toMutableList()
        if (groups.size > 1 && groups.last().length == 1) groups[groups.size - 2] += groups.removeAt(groups.size - 1)
        return groups.joinToString(" ")
    }
}

/** RFC 4648 Base32 without padding, upper case. */
internal object Base32 {
    private const val ALPHABET = "ABCDEFGHIJKLMNOPQRSTUVWXYZ234567"

    fun encode(data: ByteArray): String = buildString {
        var buffer = 0
        var bits = 0
        for (b in data) {
            buffer = (buffer shl 8) or (b.toInt() and 0xFF)
            bits += 8
            while (bits >= 5) {
                append(ALPHABET[(buffer ushr (bits - 5)) and 31])
                bits -= 5
            }
        }
        if (bits > 0) append(ALPHABET[(buffer shl (5 - bits)) and 31])
    }

    fun decode(text: String): ByteArray? {
        val out = java.io.ByteArrayOutputStream()
        var buffer = 0
        var bits = 0
        for (c in text) {
            val v = ALPHABET.indexOf(c)
            if (v < 0) return null
            buffer = (buffer shl 5) or v
            bits += 5
            if (bits >= 8) {
                out.write((buffer ushr (bits - 8)) and 0xFF)
                bits -= 8
            }
        }
        // Leftover bits must be the zero padding of the last character.
        if (bits >= 5 || buffer and ((1 shl bits) - 1) != 0) return null
        return out.toByteArray()
    }
}
