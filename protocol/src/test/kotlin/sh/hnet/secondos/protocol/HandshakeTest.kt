package sh.hnet.secondos.protocol

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import sh.hnet.secondos.protocol.crypto.CryptoFailure
import sh.hnet.secondos.protocol.crypto.KeyPair
import sh.hnet.secondos.protocol.handshake.Accepted
import sh.hnet.secondos.protocol.handshake.CodeAttempt
import sh.hnet.secondos.protocol.handshake.HandshakeRefused
import sh.hnet.secondos.protocol.handshake.PhoneHandshake
import sh.hnet.secondos.protocol.handshake.WatchHandshake
import sh.hnet.secondos.protocol.handshake.WatchPairingState
import sh.hnet.secondos.protocol.link.FrameChannel
import sh.hnet.secondos.protocol.link.SecureChannel
import sh.hnet.secondos.protocol.link.StreamFrameChannel
import sh.hnet.secondos.protocol.pairing.NumericCode
import sh.hnet.secondos.protocol.pairing.QrPayload
import sh.hnet.secondos.protocol.wire.Agreement
import sh.hnet.secondos.protocol.wire.Codec
import sh.hnet.secondos.protocol.wire.DeviceInfo
import sh.hnet.secondos.protocol.wire.Hello
import sh.hnet.secondos.protocol.wire.Negotiation
import sh.hnet.secondos.protocol.wire.OpenMode
import sh.hnet.secondos.protocol.wire.RefusalReason
import sh.hnet.secondos.protocol.wire.Service
import sh.hnet.secondos.protocol.wire.Versions
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.EOFException
import java.security.SecureRandom
import java.util.concurrent.Callable
import java.util.concurrent.Executors
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit

/** The phone and the watch handshake over an in-memory stream, as over the L2CAP channel. */
class HandshakeTest {
    private val random = SecureRandom()
    private val phoneKey = KeyPair.generate(random)
    private val watchKey = KeyPair.generate(random)

    private class State(
        override val staticKey: KeyPair,
        override val phoneStatic: ByteArray? = null,
        override val qrOffer: QrPayload? = null,
        private val numericCode: String? = null,
    ) : WatchPairingState {
        /** Attempts told to have come to nothing. */
        var wrongCodes = 0
        var reserved = 0
        var pairing = false

        override fun beginPairing(): Boolean = synchronized(this) { if (pairing) false else true.also { pairing = true } }

        override fun endPairing() = synchronized(this) { pairing = false }

        override fun reserveCodeAttempt(): CodeAttempt? = synchronized(this) {
            val code = numericCode ?: return null
            if (reserved >= 3) return null
            reserved++
            object : CodeAttempt {
                override val code = code
                override fun failed(): Int = synchronized(this@State) { 3 - ++wrongCodes }
            }
        }
    }

    /** Two ends of an in-memory channel; frames pass through the real stream framing. */
    private class QueueChannel(private val incoming: LinkedBlockingQueue<ByteArray>, private val outgoing: LinkedBlockingQueue<ByteArray>) : FrameChannel {
        override fun send(frame: ByteArray) {
            val out = ByteArrayOutputStream()
            StreamFrameChannel(ByteArrayInputStream(ByteArray(0)), out).send(frame)
            outgoing.put(out.toByteArray())
        }

        override fun receive(): ByteArray {
            val bytes = incoming.poll(20, TimeUnit.SECONDS) ?: throw EOFException("Timed out")
            if (bytes.isEmpty()) throw EOFException("Channel closed")
            return StreamFrameChannel(ByteArrayInputStream(bytes), ByteArrayOutputStream()).receive()
        }

        override fun close() = outgoing.put(ByteArray(0))
    }

    private fun pipe(): Pair<FrameChannel, FrameChannel> {
        val toWatch = LinkedBlockingQueue<ByteArray>()
        val toPhone = LinkedBlockingQueue<ByteArray>()
        return QueueChannel(toPhone, toWatch) to QueueChannel(toWatch, toPhone)
    }

    /** Runs both sides; returns the phone's channel and the watch's acceptance, or the first failure of either. */
    private fun connect(phone: (FrameChannel) -> SecureChannel, state: WatchPairingState): Pair<SecureChannel, Accepted> {
        val (p, w) = pipe()
        val pool = Executors.newFixedThreadPool(2)
        try {
            val watch = pool.submit(Callable { runCatching { WatchHandshake.accept(w, state, random) }.also { r -> if (r.isFailure) w.close() } })
            val phoneResult = runCatching { phone(p) }.also { if (it.isFailure) p.close() }
            val watchResult = watch.get(30, TimeUnit.SECONDS)
            phoneResult.exceptionOrNull()?.let { throw it }
            watchResult.exceptionOrNull()?.let { throw it }
            return phoneResult.getOrThrow() to watchResult.getOrThrow()
        } finally {
            pool.shutdownNow()
        }
    }

    private fun hello(name: String): Hello = Negotiation.localHello(DeviceInfo(name = name), Service.entries)

    @Test fun pairingWithQrThenSessions() {
        val qr = QrPayload.create(watchKey.publicKey, Versions.CORE, Versions.PROTOCOL_MIN, Versions.PROTOCOL_MAX, random)
        val scanned = QrPayload.decode(qr.encode())!!
        val (phone, watch) = connect({ ch ->
            PhoneHandshake.pairWithQr(ch, phoneKey, scanned, random).also { it.send(Codec.frame(hello("Pixel"))) }
        }, State(watchKey, qrOffer = qr))
        assertEquals(OpenMode.PAIR_QR, watch.mode)
        assertArrayEquals(phoneKey.publicKey, watch.phoneStatic)
        assertArrayEquals(watchKey.publicKey, phone.remoteStatic)
        assertArrayEquals(phone.handshakeHash, watch.channel.handshakeHash)
        // The watch read the phone's Hello inside the handshake: it proved the secret.
        val remote = Codec.decode(watch.firstFrames.single()) as Hello
        assertEquals("Pixel", remote.device?.name)
        assertTrue(Negotiation.agree(hello("Watch"), remote) is Agreement.Agreed)

        exchange(phone, watch.channel)

        // The next connection: a session with both keys known.
        val (phone2, watch2) = connect({ ch -> PhoneHandshake.session(ch, phoneKey, watchKey.publicKey, random) }, State(watchKey, phoneStatic = phoneKey.publicKey))
        assertEquals(OpenMode.SESSION, watch2.mode)
        exchange(phone2, watch2.channel)
    }

    @Test fun pairingWithTheTypedCode() {
        val code = NumericCode.generate(random)
        val (phone, watch) = connect({ ch -> PhoneHandshake.pairWithCode(ch, phoneKey, code, random) }, State(watchKey, numericCode = code))
        assertEquals(OpenMode.PAIR_CODE, watch.mode)
        assertArrayEquals(phoneKey.publicKey, watch.phoneStatic)
        assertArrayEquals(watchKey.publicKey, phone.remoteStatic)
        exchange(phone, watch.channel)
    }

    @Test fun aWrongTypedCodeIsRefusedAndCounted() {
        val state = State(watchKey, numericCode = "482913075")
        for (left in listOf(2, 1)) {
            val refused = assertRefused(RefusalReason.WRONG_CODE) { connect({ ch -> PhoneHandshake.pairWithCode(ch, phoneKey, "482913076", random) }, state) }
            assertEquals(left, refused.attemptsLeft)
        }
        assertRefused(RefusalReason.TOO_MANY_ATTEMPTS) { connect({ ch -> PhoneHandshake.pairWithCode(ch, phoneKey, "000000000", random) }, state) }
        assertEquals(3, state.wrongCodes)
    }

    @Test fun aFourthTypedCodeIsRefusedWithoutAGuess() {
        val state = State(watchKey, numericCode = "482913075")
        repeat(3) {
            try {
                connect({ ch -> PhoneHandshake.pairWithCode(ch, phoneKey, "000000000", random) }, state)
            } catch (_: HandshakeRefused) {
            }
        }
        // The code's attempts are taken: a fourth try, even with the right code, gets no check at all
        assertRefused(RefusalReason.CODE_EXPIRED) { connect({ ch -> PhoneHandshake.pairWithCode(ch, phoneKey, "482913075", random) }, state) }
    }

    @Test fun aPhoneThatGoesAwayUsesItsAttemptUpAndTheWatchHearsOfIt() {
        val state = State(watchKey, numericCode = "482913075")
        // It opens the channel and is gone before its first word about the code
        repeat(3) {
            try {
                connect({ ch ->
                    PhoneHandshake.pairWithCode(object : FrameChannel by ch {
                        override fun receive(): ByteArray = throw EOFException("Gone")
                    }, phoneKey, "482913075", random)
                }, state)
                fail("Paired without an answer")
            } catch (_: EOFException) {
            }
        }
        // Told each time, once: after the last one the watch shows a new code
        assertEquals(3, state.wrongCodes)
        assertEquals(3, state.reserved)
    }

    @Test fun aCodeTypedWithNoneShownHasExpired() {
        assertRefused(RefusalReason.CODE_EXPIRED) { connect({ ch -> PhoneHandshake.pairWithCode(ch, phoneKey, "482913075", random) }, State(watchKey)) }
    }

    @Test fun aSecondPairingAtOnceIsBusy() {
        val state = State(watchKey, numericCode = "482913075")
        state.beginPairing()
        assertRefused(RefusalReason.BUSY) { connect({ ch -> PhoneHandshake.pairWithCode(ch, phoneKey, "482913075", random) }, state) }
    }

    @Test fun aDestroyedKeyFailsClosed() {
        val key = KeyPair.generate(random)
        key.destroy()
        try {
            key.privateKey
            fail("A destroyed key was usable")
        } catch (_: CryptoFailure) {
        }
    }

    @Test fun anOldQrCodeIsRefused() {
        val shown = QrPayload.create(watchKey.publicKey, Versions.CORE, 1, 1, random)
        val old = QrPayload.create(watchKey.publicKey, Versions.CORE, 1, 1, random)
        assertRefused(RefusalReason.CODE_EXPIRED) { connect({ ch -> PhoneHandshake.pairWithQr(ch, phoneKey, old, random) }, State(watchKey, qrOffer = shown)) }
    }

    @Test fun aQrCodeWithAnotherSecretNeverPairs() {
        // Same tag (seen over the air), but not the secret: the phone can't finish, the watch stores nothing.
        val shown = QrPayload.create(watchKey.publicKey, Versions.CORE, 1, 1, random)
        val forged = QrPayload(Versions.CORE, 1, 1, shown.tag, watchKey.publicKey, ByteArray(16))
        try {
            connect({ ch -> PhoneHandshake.pairWithQr(ch, phoneKey, forged, random).also { it.send(Codec.frame(hello("x"))) } }, State(watchKey, qrOffer = shown))
            fail("Paired without the secret")
        } catch (_: CryptoFailure) {
        }
    }

    @Test fun aWatchWithAPhoneRefusesPairing() {
        val qr = QrPayload.create(watchKey.publicKey, Versions.CORE, 1, 1, random)
        val state = State(watchKey, phoneStatic = KeyPair.generate(random).publicKey, qrOffer = qr)
        assertRefused(RefusalReason.HAS_PHONE) { connect({ ch -> PhoneHandshake.pairWithQr(ch, phoneKey, qr, random) }, state) }
    }

    @Test fun aForgottenPhoneIsRefused() {
        assertRefused(RefusalReason.NOT_PAIRED) { connect({ ch -> PhoneHandshake.session(ch, phoneKey, watchKey.publicKey, random) }, State(watchKey)) }
        // The watch knows another phone: KK fails on the static keys.
        val other = State(watchKey, phoneStatic = KeyPair.generate(random).publicKey)
        assertRefused(RefusalReason.NOT_PAIRED) { connect({ ch -> PhoneHandshake.session(ch, phoneKey, watchKey.publicKey, random) }, other) }
    }

    @Test fun versionsAgreeOrSayWhoIsOlder() {
        val mine = hello("a")
        val newer = Hello(Versions.CORE, Versions.PROTOCOL_MAX + 1, Versions.PROTOCOL_MAX + 2)
        val older = Hello(Versions.CORE, 0, Versions.PROTOCOL_MIN - 1)
        assertEquals(Agreement.Mismatch(peerIsNewer = true), Negotiation.agree(mine, newer))
        assertEquals(Agreement.Mismatch(peerIsNewer = false), Negotiation.agree(mine, older))
        val agreed = Negotiation.agree(mine, Hello(Versions.CORE, 1, 1, services = listOf(sh.hnet.secondos.protocol.wire.ServiceVersion(Service.TIME.id, 1)))) as Agreement.Agreed
        assertTrue(agreed.has(Service.TIME))
        assertTrue(!agreed.has(Service.OPTIONS))
    }

    /** Encrypted frames both ways, several per message. */
    private fun exchange(phone: SecureChannel, watch: SecureChannel) {
        val frames = listOf(Codec.frame(sh.hnet.secondos.protocol.wire.Ping(7), id = 1), Codec.frame(sh.hnet.secondos.protocol.wire.TimeChanged(true), id = 2))
        phone.send(frames)
        val received = watch.receive()
        assertEquals(listOf(1L, 2L), received.map { it.id })
        assertEquals(sh.hnet.secondos.protocol.wire.Ping(7), Codec.decode(received[0]))
        watch.send(Codec.frame(sh.hnet.secondos.protocol.wire.Pong(7), replyTo = 1))
        assertEquals(1L, phone.receive().single().replyTo)
    }

    private fun assertRefused(reason: RefusalReason, block: () -> Unit): HandshakeRefused {
        try {
            block()
        } catch (e: HandshakeRefused) {
            assertEquals(reason, e.reason)
            return e
        }
        fail("Expected a refusal: $reason")
        error("unreachable")
    }
}
