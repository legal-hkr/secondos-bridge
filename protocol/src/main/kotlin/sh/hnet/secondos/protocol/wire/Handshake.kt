package sh.hnet.secondos.protocol.wire

import kotlinx.serialization.Serializable
import kotlinx.serialization.protobuf.ProtoNumber

// The messages before the encrypted channel exists (the fixed core: never changed, only extended with optional
// fields). Each travels in its own transport frame whose first byte is its kind (`PreFrame`).

/** The phone opens the channel and says what it wants. Bound into the Noise prologue as sent. */
@Serializable
class Open(
    @ProtoNumber(1) val coreVersion: Int,
    @ProtoNumber(2) val mode: Int,
    /** The QR code's pairing tag (mode [OpenMode.PAIR_QR] only). */
    @ProtoNumber(3) val tag: ByteArray? = null,
) {
    val openMode: OpenMode get() = OpenMode.of(mode)
}

enum class OpenMode(val code: Int) {
    UNKNOWN(0),

    /** A paired phone's session: Noise KK. */
    SESSION(1),

    /** Pairing from the QR code: Noise IKpsk2. */
    PAIR_QR(2),

    /** Pairing from the typed code: J-PAKE, then Noise XXpsk3. */
    PAIR_CODE(3);

    companion object {
        fun of(code: Int) = entries.firstOrNull { it.code == code } ?: UNKNOWN
    }
}

/** The watch's refusal, instead of its next message. Unauthenticated: a hint for the UI, never a security decision. */
@Serializable
data class Refusal(
    @ProtoNumber(1) val reason: Int,
    /** With [RefusalReason.WRONG_CODE]: the typed code's attempts left (SPEC §4.3). */
    @ProtoNumber(2) val attemptsLeft: Int? = null,
) {
    val refusalReason: RefusalReason get() = RefusalReason.of(reason)
}

enum class RefusalReason(val code: Int) {
    UNKNOWN(0),

    /** The watch speaks another core version. */
    CORE_VERSION(1),

    /** A session from a phone the watch doesn't know: it forgot this phone. */
    NOT_PAIRED(2),

    /** Pairing while the watch has a phone already. */
    HAS_PHONE(3),

    /** No pairing code shown, or another one than the phone used. */
    CODE_EXPIRED(4),

    /** Too many wrong typed codes: the watch shows a new one. */
    TOO_MANY_ATTEMPTS(5),

    /** The typed code was wrong; attempts are left. */
    WRONG_CODE(6),

    /** Another phone is pairing or connected right now. */
    BUSY(7);

    companion object {
        fun of(code: Int) = entries.firstOrNull { it.code == code } ?: UNKNOWN
    }
}

/** A Noise handshake message. */
@Serializable
class NoiseMessage(@ProtoNumber(1) val data: ByteArray)

@Serializable
class PakeRound1(
    @ProtoNumber(1) val gx1: ByteArray,
    @ProtoNumber(2) val gx2: ByteArray,
    @ProtoNumber(3) val proofX1: List<ByteArray>,
    @ProtoNumber(4) val proofX2: List<ByteArray>,
)

@Serializable
class PakeRound2(
    @ProtoNumber(1) val a: ByteArray,
    @ProtoNumber(2) val proofX2s: List<ByteArray>,
)

@Serializable
class PakeRound3(@ProtoNumber(1) val mac: ByteArray)

/** One J-PAKE step of either side: the rounds it carries, in the order of LOGIKA-2 §3. */
@Serializable
class PakeMessage(
    @ProtoNumber(1) val round1: PakeRound1? = null,
    @ProtoNumber(2) val round2: PakeRound2? = null,
    @ProtoNumber(3) val round3: PakeRound3? = null,
)
