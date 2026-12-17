package sh.hnet.secondos.protocol.crypto

import org.bouncycastle.crypto.CryptoException
import org.bouncycastle.crypto.agreement.jpake.JPAKEParticipant
import org.bouncycastle.crypto.agreement.jpake.JPAKEPrimeOrderGroups
import org.bouncycastle.crypto.agreement.jpake.JPAKERound1Payload
import org.bouncycastle.crypto.agreement.jpake.JPAKERound2Payload
import org.bouncycastle.crypto.agreement.jpake.JPAKERound3Payload
import org.bouncycastle.crypto.digests.SHA256Digest
import org.bouncycastle.util.BigIntegers
import sh.hnet.secondos.protocol.wire.PakeRound1
import sh.hnet.secondos.protocol.wire.PakeRound2
import sh.hnet.secondos.protocol.wire.PakeRound3
import java.math.BigInteger
import java.security.SecureRandom

/**
 * J-PAKE (RFC 8236) over the 3072-bit group, with the typed pairing code as the password: the phone and the watch
 * agree on a key only if both know the code, and an eavesdropper learns nothing to guess the code with offline.
 * An active attacker gets one guess per attempt; the watch allows three per code (LOGIKA-2 §3).
 *
 * Bouncy Castle's elliptic-curve variant can't rebuild a received proof (its constructor is package-private), so
 * the finite-field variant is used; it costs a few hundred milliseconds once per pairing.
 *
 * Order (LOGIKA-2 §3): phone round 1; watch rounds 1 and 2; phone rounds 2 and 3; watch round 3.
 */
class CodePake(isPhone: Boolean, code: String, random: SecureRandom) {
    private val ownId = if (isPhone) PHONE_ID else WATCH_ID
    private val participant = JPAKEParticipant(ownId, code.toCharArray(), GROUP, SHA256Digest(), random)
    private var keyingMaterial: BigInteger? = null

    // Bouncy Castle checks the peer's round only after creating its own, and refuses to create it afterwards: each
    // round is created as soon as it can be (round 1 now, round 2 after the peer's round 1, round 3 with the key).
    private val ownRound1 = participant.createRound1PayloadToSend()
    private var ownRound2: JPAKERound2Payload? = null
    private var ownRound3: JPAKERound3Payload? = null

    fun round1(): PakeRound1 = ownRound1.let {
        PakeRound1(it.gx1.bytes(), it.gx2.bytes(), it.knowledgeProofForX1.map { p -> p.bytes() }, it.knowledgeProofForX2.map { p -> p.bytes() })
    }

    fun receiveRound1(round: PakeRound1) = verify {
        participant.validateRound1PayloadReceived(
            JPAKERound1Payload(peerId, round.gx1.int(), round.gx2.int(), round.proofX1.proof(), round.proofX2.proof()),
        )
        ownRound2 = participant.createRound2PayloadToSend()
    }

    fun round2(): PakeRound2 = requireNotNull(ownRound2) { "Round 2 needs the peer's round 1" }.let {
        PakeRound2(it.a.bytes(), it.knowledgeProofForX2s.map { p -> p.bytes() })
    }

    fun receiveRound2(round: PakeRound2) = verify {
        participant.validateRound2PayloadReceived(JPAKERound2Payload(peerId, round.a.int(), round.proofX2s.proof()))
        val key = participant.calculateKeyingMaterial()
        keyingMaterial = key
        ownRound3 = participant.createRound3PayloadToSend(key)
    }

    fun round3(): PakeRound3 = PakeRound3(requireNotNull(ownRound3) { "Round 3 needs the key" }.macTag.bytes())

    /** Fails when the peer typed (or showed) a different code. */
    fun receiveRound3(round: PakeRound3) = verify {
        participant.validateRound3PayloadReceived(JPAKERound3Payload(peerId, round.mac.int()), requireNotNull(keyingMaterial))
    }

    /** The key both sides now share, as the pre-shared key of the Noise XXpsk3 handshake that follows. */
    fun psk(): ByteArray {
        val material = BigIntegers.asUnsignedByteArray(GROUP_BYTES, requireNotNull(keyingMaterial))
        return Suite.hkdf(material, "SecondOS J-PAKE", "Noise psk").also { material.fill(0) }
    }

    private val peerId get() = if (ownId == PHONE_ID) WATCH_ID else PHONE_ID

    private inline fun verify(block: () -> Unit) {
        try {
            block()
        } catch (e: CryptoException) {
            throw CryptoFailure("J-PAKE check failed", e)
        } catch (e: RuntimeException) {
            // A malformed number or a proof of the wrong length is a failed check too, never a crash.
            throw CryptoFailure("J-PAKE message malformed", e)
        }
    }

    // Two's complement, sign included: Bouncy Castle's round-3 MAC tag is a signed number and may be negative.
    private fun BigInteger.bytes(): ByteArray = toByteArray()
    private fun ByteArray.int(): BigInteger = if (isEmpty()) throw CryptoFailure("Empty number") else BigInteger(this)
    private fun List<ByteArray>.proof(): Array<BigInteger> = Array(size) { this[it].int() }

    companion object {
        private const val PHONE_ID = "SecondOS phone"
        private const val WATCH_ID = "SecondOS watch"
        private val GROUP = JPAKEPrimeOrderGroups.NIST_3072
        private const val GROUP_BYTES = 384
    }
}
