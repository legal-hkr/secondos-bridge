package sh.hnet.secondos.protocol.handshake

import kotlinx.serialization.KSerializer
import kotlinx.serialization.SerializationException
import sh.hnet.secondos.protocol.crypto.CodePake
import sh.hnet.secondos.protocol.crypto.CryptoFailure
import sh.hnet.secondos.protocol.crypto.HandshakeState
import sh.hnet.secondos.protocol.crypto.KeyPair
import sh.hnet.secondos.protocol.crypto.NoisePattern
import sh.hnet.secondos.protocol.crypto.Suite
import sh.hnet.secondos.protocol.crypto.constantTimeEquals
import sh.hnet.secondos.protocol.link.FrameChannel
import sh.hnet.secondos.protocol.link.SecureChannel
import sh.hnet.secondos.protocol.pairing.QrPayload
import sh.hnet.secondos.protocol.wire.Codec
import sh.hnet.secondos.protocol.wire.Frame
import sh.hnet.secondos.protocol.wire.MalformedMessage
import sh.hnet.secondos.protocol.wire.NoiseMessage
import sh.hnet.secondos.protocol.wire.Open
import sh.hnet.secondos.protocol.wire.OpenMode
import sh.hnet.secondos.protocol.wire.PakeMessage
import sh.hnet.secondos.protocol.wire.Refusal
import sh.hnet.secondos.protocol.wire.RefusalReason
import sh.hnet.secondos.protocol.wire.Versions
import java.security.SecureRandom

/** The watch refused, before any key was agreed (LOGIKA-2 §3). */
class HandshakeRefused(val reason: RefusalReason, val attemptsLeft: Int? = null) : Exception("Refused: $reason")

/**
 * The frames before the encrypted channel: one kind byte, then the message. The fixed core (LOGIKA-2 §5): these
 * kinds and their meaning never change.
 */
internal object PreFrame {
    const val OPEN: Byte = 1
    const val REFUSAL: Byte = 2
    const val NOISE: Byte = 3
    const val PAKE: Byte = 4

    fun <T> encode(kind: Byte, serializer: KSerializer<T>, message: T): ByteArray = byteArrayOf(kind) + Codec.protoBuf.encodeToByteArray(serializer, message)

    fun kind(frame: ByteArray): Byte = frame.firstOrNull() ?: throw MalformedMessage("Empty frame")

    fun <T> decode(frame: ByteArray, serializer: KSerializer<T>): T = try {
        Codec.protoBuf.decodeFromByteArray(serializer, frame.copyOfRange(1, frame.size))
    } catch (e: SerializationException) {
        throw MalformedMessage("Bad handshake message", e)
    } catch (e: IllegalArgumentException) {
        throw MalformedMessage("Bad handshake message", e)
    }

    /** The next frame of [expected] kind; a refusal instead throws [HandshakeRefused]. */
    fun expect(channel: FrameChannel, expected: Byte): ByteArray {
        val frame = channel.receive()
        return when (kind(frame)) {
            expected -> frame
            REFUSAL -> decode(frame, Refusal.serializer()).let { throw HandshakeRefused(it.refusalReason, it.attemptsLeft) }
            else -> throw MalformedMessage("Unexpected handshake frame ${kind(frame)}")
        }
    }
}

private val PROLOGUE_LABEL = "SecondOS bridge".encodeToByteArray()

/** The Noise prologue: our label, the [Open] exactly as sent, and for a typed code the J-PAKE transcript's hash. */
private fun prologue(openFrame: ByteArray, pakeTranscript: ByteArray? = null) =
    PROLOGUE_LABEL + openFrame + (pakeTranscript?.let { Suite.hash(it) } ?: ByteArray(0))

private fun sendNoise(channel: FrameChannel, data: ByteArray) = channel.send(PreFrame.encode(PreFrame.NOISE, NoiseMessage.serializer(), NoiseMessage(data)))

private fun receiveNoise(channel: FrameChannel): ByteArray = PreFrame.decode(PreFrame.expect(channel, PreFrame.NOISE), NoiseMessage.serializer()).data

/** Runs [block] on a handshake; a failure overwrites its secrets before going on (review, 17 Dec 2026). */
private inline fun <T> HandshakeState.guarded(block: (HandshakeState) -> T): T = try {
    block(this)
} catch (e: Throwable) {
    destroy()
    throw e
}

/** The phone's side: it always opens the channel (LOGIKA-2 §3, §4). */
object PhoneHandshake {
    /** A paired phone's session: Noise KK with both static keys known. */
    fun session(channel: FrameChannel, phone: KeyPair, watchStatic: ByteArray, random: SecureRandom): SecureChannel {
        val open = sendOpen(channel, Open(Versions.CORE, OpenMode.SESSION.code))
        return HandshakeState(NoisePattern.KK, true, prologue(open), phone, watchStatic, null, random).guarded { noise ->
            sendNoise(channel, noise.writeMessage())
            noise.readMessage(receiveNoise(channel))
            SecureChannel(channel, noise.split())
        }
    }

    /**
     * Pairing from the QR code: Noise IKpsk2 with the watch's key from the code and the code's secret as the psk.
     * The watch learns the phone knew the secret from the first encrypted message, so the caller sends its
     * [sh.hnet.secondos.protocol.wire.Hello] at once.
     */
    fun pairWithQr(channel: FrameChannel, phone: KeyPair, qr: QrPayload, random: SecureRandom): SecureChannel {
        val open = sendOpen(channel, Open(Versions.CORE, OpenMode.PAIR_QR.code, qr.tag))
        return HandshakeState(NoisePattern.IK_PSK2, true, prologue(open), phone, qr.watchPublicKey, qr.psk(), random).guarded { noise ->
            sendNoise(channel, noise.writeMessage())
            noise.readMessage(receiveNoise(channel))
            SecureChannel(channel, noise.split())
        }
    }

    /** Pairing from a typed code: J-PAKE proves both know the code, then Noise XXpsk3 exchanges the static keys. */
    fun pairWithCode(channel: FrameChannel, phone: KeyPair, code: String, random: SecureRandom): SecureChannel {
        val open = sendOpen(channel, Open(Versions.CORE, OpenMode.PAIR_CODE.code))
        val transcript = java.io.ByteArrayOutputStream()
        val pake = CodePake(isPhone = true, code = code, random = random)

        fun send(message: PakeMessage) = PreFrame.encode(PreFrame.PAKE, PakeMessage.serializer(), message).also { transcript.write(it); channel.send(it) }
        fun receive(): PakeMessage = PreFrame.expect(channel, PreFrame.PAKE).let { transcript.write(it); PreFrame.decode(it, PakeMessage.serializer()) }

        send(PakeMessage(round1 = pake.round1()))
        val watch1 = receive()
        pake.receiveRound1(watch1.round1 ?: throw MalformedMessage("No round 1"))
        val round2 = pake.round2()
        pake.receiveRound2(watch1.round2 ?: throw MalformedMessage("No round 2"))
        send(PakeMessage(round2 = round2, round3 = pake.round3()))
        // A wrong code: the watch refuses here (WRONG_CODE or TOO_MANY_ATTEMPTS).
        pake.receiveRound3(receive().round3 ?: throw MalformedMessage("No round 3"))

        return HandshakeState(NoisePattern.XX_PSK3, true, prologue(open, transcript.toByteArray()), phone, null, pake.psk(), random).guarded { noise ->
            sendNoise(channel, noise.writeMessage())
            noise.readMessage(receiveNoise(channel))
            sendNoise(channel, noise.writeMessage())
            SecureChannel(channel, noise.split())
        }
    }

    private fun sendOpen(channel: FrameChannel, open: Open): ByteArray =
        PreFrame.encode(PreFrame.OPEN, Open.serializer(), open).also { channel.send(it) }
}

/** One attempt with the typed code, reserved before the code is checked (the limit holds for parallel channels). */
interface CodeAttempt {
    val code: String

    /**
     * The attempt came to nothing – a wrong guess, or a phone that went away in the middle: the attempts left with
     * this code; 0 when they are used up (the watch shows a new code). Told once.
     */
    fun failed(): Int
}

/** What the watch knows while accepting a channel; the bridge implements it over its key store and pairing screen. */
interface WatchPairingState {
    val staticKey: KeyPair

    /** The paired phone's static key, or null with no phone. */
    val phoneStatic: ByteArray?

    /** The QR code on screen now, or null when no pairing screen is open. */
    val qrOffer: QrPayload?

    /** One pairing handshake at a time (review, 17 Dec 2026): false refuses another with BUSY. Ended by [endPairing]. */
    fun beginPairing(): Boolean

    fun endPairing()

    /** Takes one attempt of the typed code on screen now; null when none is shown. */
    fun reserveCodeAttempt(): CodeAttempt?
}

/** The phone's QR secret didn't check out: its first encrypted message failed (the watch shows a new code). */
class PairingSecretFailed(cause: Throwable) : Exception("The pairing secret didn't match", cause)

/**
 * A channel the watch accepted. In the pairing modes the phone is new: [phoneStatic] is to be stored, and [offer] –
 * the [QrPayload] or the [CodeAttempt] it paired with – lets the watch commit it only while that offer is current.
 */
class Accepted(val mode: OpenMode, val channel: SecureChannel, val phoneStatic: ByteArray, val firstFrames: List<Frame>, val offer: Any? = null)

/** The watch's side: it answers the phone's [Open]. */
object WatchHandshake {
    fun accept(channel: FrameChannel, state: WatchPairingState, random: SecureRandom): Accepted {
        val openFrame = PreFrame.expect(channel, PreFrame.OPEN)
        val open = PreFrame.decode(openFrame, Open.serializer())
        if (open.coreVersion != Versions.CORE) refuse(channel, RefusalReason.CORE_VERSION)
        return when (open.openMode) {
            OpenMode.SESSION -> session(channel, state, openFrame, random)
            OpenMode.PAIR_QR, OpenMode.PAIR_CODE -> {
                if (state.phoneStatic != null) refuse(channel, RefusalReason.HAS_PHONE)
                if (!state.beginPairing()) refuse(channel, RefusalReason.BUSY)
                try {
                    if (open.openMode == OpenMode.PAIR_QR) pairWithQr(channel, state, open, openFrame, random) else pairWithCode(channel, state, openFrame, random)
                } finally {
                    state.endPairing()
                }
            }
            OpenMode.UNKNOWN -> throw MalformedMessage("Unknown open mode ${open.mode}")
        }
    }

    private fun session(channel: FrameChannel, state: WatchPairingState, openFrame: ByteArray, random: SecureRandom): Accepted {
        val phone = state.phoneStatic ?: refuse(channel, RefusalReason.NOT_PAIRED)
        return HandshakeState(NoisePattern.KK, false, prologue(openFrame), state.staticKey, phone, null, random).guarded { noise ->
            try {
                // KK's first message proves the phone's static key (ss): a forgotten phone fails here.
                noise.readMessage(receiveNoise(channel))
            } catch (e: CryptoFailure) {
                refuse(channel, RefusalReason.NOT_PAIRED, e)
            }
            sendNoise(channel, noise.writeMessage())
            Accepted(OpenMode.SESSION, SecureChannel(channel, noise.split()), phone, emptyList())
        }
    }

    private fun pairWithQr(channel: FrameChannel, state: WatchPairingState, open: Open, openFrame: ByteArray, random: SecureRandom): Accepted {
        val offer = state.qrOffer
        val tag = open.tag
        if (offer == null || tag == null || !constantTimeEquals(offer.tag, tag)) refuse(channel, RefusalReason.CODE_EXPIRED)
        val secure = HandshakeState(NoisePattern.IK_PSK2, false, prologue(openFrame), state.staticKey, null, offer.psk(), random).guarded { noise ->
            noise.readMessage(receiveNoise(channel))
            sendNoise(channel, noise.writeMessage())
            SecureChannel(channel, noise.split())
        }
        // IKpsk2 mixes the psk into the watch's message: only the phone's first encrypted message proves it knew the
        // secret. Until it decrypts, nothing is stored.
        val first = try {
            secure.receive()
        } catch (e: CryptoFailure) {
            throw PairingSecretFailed(e)
        }
        return Accepted(OpenMode.PAIR_QR, secure, secure.remoteStatic, first, offer)
    }

    private fun pairWithCode(channel: FrameChannel, state: WatchPairingState, openFrame: ByteArray, random: SecureRandom): Accepted {
        // The attempt is taken before anything is checked: parallel channels can't guess more often than the limit
        val attempt = state.reserveCodeAttempt() ?: refuse(channel, RefusalReason.CODE_EXPIRED)
        var told = false
        fun failed(): Int = attempt.failed().also { told = true }
        try {
            return prove(channel, state, attempt, ::failed, openFrame, random)
        } catch (e: Exception) {
            // Without a guess the attempt is gone too, and it may have been the last: the code on the screen was then
            // refused until it ran out (review)
            if (!told) failed()
            throw e
        }
    }

    private fun prove(channel: FrameChannel, state: WatchPairingState, attempt: CodeAttempt, failed: () -> Int, openFrame: ByteArray, random: SecureRandom): Accepted {
        val transcript = java.io.ByteArrayOutputStream()
        val pake = CodePake(isPhone = false, code = attempt.code, random = random)

        fun send(message: PakeMessage) = PreFrame.encode(PreFrame.PAKE, PakeMessage.serializer(), message).also { transcript.write(it); channel.send(it) }
        fun receive(): PakeMessage = PreFrame.expect(channel, PreFrame.PAKE).let { transcript.write(it); PreFrame.decode(it, PakeMessage.serializer()) }

        pake.receiveRound1(receive().round1 ?: throw MalformedMessage("No round 1"))
        send(PakeMessage(round1 = pake.round1(), round2 = pake.round2()))
        val phone2 = receive()
        try {
            pake.receiveRound2(phone2.round2 ?: throw MalformedMessage("No round 2"))
            pake.receiveRound3(phone2.round3 ?: throw MalformedMessage("No round 3"))
        } catch (e: CryptoFailure) {
            // The usual cause: a different code. The attempt was taken already.
            val left = failed()
            if (left <= 0) refuse(channel, RefusalReason.TOO_MANY_ATTEMPTS, e) else refuse(channel, RefusalReason.WRONG_CODE, e, left)
        }
        send(PakeMessage(round3 = pake.round3()))

        val secure = HandshakeState(NoisePattern.XX_PSK3, false, prologue(openFrame, transcript.toByteArray()), state.staticKey, null, pake.psk(), random).guarded { noise ->
            noise.readMessage(receiveNoise(channel))
            sendNoise(channel, noise.writeMessage())
            noise.readMessage(receiveNoise(channel))
            SecureChannel(channel, noise.split())
        }
        return Accepted(OpenMode.PAIR_CODE, secure, secure.remoteStatic, emptyList(), attempt)
    }

    private fun refuse(channel: FrameChannel, reason: RefusalReason, cause: Throwable? = null, attemptsLeft: Int? = null): Nothing {
        try {
            channel.send(PreFrame.encode(PreFrame.REFUSAL, Refusal.serializer(), Refusal(reason.code, attemptsLeft)))
        } catch (_: java.io.IOException) {
            // The phone is gone already; the refusal was only a hint.
        }
        throw HandshakeRefused(reason, attemptsLeft).also { if (cause != null) it.initCause(cause) }
    }
}
