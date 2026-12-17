package sh.hnet.secondos.protocol.crypto

import java.security.SecureRandom

/**
 * The Noise Protocol Framework (revision 34), as far as the bridge uses it: the suite 25519_ChaChaPoly_SHA256 and
 * the patterns KK (every session), IKpsk2 (pairing by the QR code) and XXpsk3 (pairing by a typed code, after
 * J-PAKE). Checked against the cacophony test vectors (`NoiseVectorsTest`).
 */
enum class NoisePattern(
    val patternName: String,
    internal val initiatorPreMessage: List<String>,
    internal val responderPreMessage: List<String>,
    internal val messages: List<List<String>>,
) {
    KK("KK", listOf("s"), listOf("s"), listOf(listOf("e", "es", "ss"), listOf("e", "ee", "se"))),
    IK_PSK2("IKpsk2", emptyList(), listOf("s"), listOf(listOf("e", "es", "s", "ss"), listOf("e", "ee", "se", "psk"))),
    XX_PSK3("XXpsk3", emptyList(), emptyList(), listOf(listOf("e"), listOf("e", "ee", "s", "es"), listOf("s", "se", "psk")));

    val protocolName: String get() = "Noise_${patternName}_25519_ChaChaPoly_SHA256"
    internal val usesPsk: Boolean get() = messages.any { "psk" in it }
}

/** A Noise CipherState: a key and a 64-bit nonce counter. */
class CipherState internal constructor(private var key: ByteArray?) {
    private var nonce = 0L

    /** Destroyed: every use fails, never passes data through as a keyless state does (review, 17 Dec 2026). */
    private var destroyed = false

    internal val hasKey: Boolean @Synchronized get() = key != null

    /** Without a key (only early in a handshake) Noise passes the data through as it is. */
    @Synchronized
    fun encrypt(ad: ByteArray, plaintext: ByteArray): ByteArray {
        if (destroyed) throw CryptoFailure("Cipher destroyed")
        val k = key ?: return plaintext
        return Suite.encrypt(k, nextNonce(), ad, plaintext)
    }

    @Synchronized
    fun decrypt(ad: ByteArray, ciphertext: ByteArray): ByteArray {
        if (destroyed) throw CryptoFailure("Cipher destroyed")
        val k = key ?: return ciphertext
        // The nonce moves on only after a message decrypts: a forged one doesn't desynchronize the stream.
        val plaintext = Suite.decrypt(k, nonce, ad, ciphertext)
        nextNonce()
        return plaintext
    }

    private fun nextNonce(): Long {
        // 2^64 - 1 is reserved by the specification; a session never gets near it.
        if (nonce == -1L) throw CryptoFailure("Nonce exhausted")
        return nonce++
    }

    /** Overwrites the key; the state is unusable afterwards. */
    @Synchronized
    fun destroy() {
        destroyed = true
        key?.fill(0)
        key = null
    }
}

internal class SymmetricState(protocolName: String) {
    private val nameBytes = protocolName.encodeToByteArray()
    var hash: ByteArray = if (nameBytes.size <= Suite.HASH_LEN) nameBytes.copyOf(Suite.HASH_LEN) else Suite.hash(nameBytes)
        private set
    private var chainingKey = hash.copyOf()
    private var cipher = CipherState(null)

    val hasKey: Boolean get() = cipher.hasKey

    fun mixKey(ikm: ByteArray) {
        val (ck, k) = Suite.noiseHkdf(chainingKey, ikm, 2)
        replace(ck, k)
    }

    /** The new chaining key and cipher; the old ones are overwritten, not left for the collector. */
    private fun replace(ck: ByteArray, k: ByteArray) {
        chainingKey.fill(0)
        chainingKey = ck
        cipher.destroy()
        cipher = CipherState(k)
    }

    fun mixHash(data: ByteArray) {
        hash = Suite.hash(hash, data)
    }

    fun mixKeyAndHash(ikm: ByteArray) {
        val (ck, h, k) = Suite.noiseHkdf(chainingKey, ikm, 3)
        mixHash(h)
        replace(ck, k)
    }

    fun encryptAndHash(plaintext: ByteArray): ByteArray = cipher.encrypt(hash, plaintext).also { mixHash(it) }

    fun decryptAndHash(ciphertext: ByteArray): ByteArray = cipher.decrypt(hash, ciphertext).also { mixHash(ciphertext) }

    fun split(): Pair<CipherState, CipherState> {
        val (k1, k2) = Suite.noiseHkdf(chainingKey, ByteArray(0), 2)
        destroy()
        return CipherState(k1) to CipherState(k2)
    }

    fun destroy() {
        chainingKey.fill(0)
        cipher.destroy()
    }
}

/** The result of a finished handshake: the two directions' ciphers and the handshake hash (for channel binding). */
class NoiseTransport(val send: CipherState, val receive: CipherState, val handshakeHash: ByteArray, val remoteStatic: ByteArray)

/**
 * One side of a Noise handshake. [localStatic] is required by every pattern here; [remoteStatic] is the peer's key
 * known in advance (KK both, IK the responder's for the initiator); [psk] is required by the psk patterns.
 * The internal constructor's fixed ephemeral key exists for the test vectors only.
 */
class HandshakeState internal constructor(
    private val pattern: NoisePattern,
    private val initiator: Boolean,
    prologue: ByteArray,
    private val localStatic: KeyPair,
    remoteStatic: ByteArray?,
    private val psk: ByteArray?,
    private val random: SecureRandom,
    private val fixedEphemeral: KeyPair?,
) {
    constructor(
        pattern: NoisePattern,
        initiator: Boolean,
        prologue: ByteArray,
        localStatic: KeyPair,
        remoteStatic: ByteArray?,
        psk: ByteArray?,
        random: SecureRandom,
    ) : this(pattern, initiator, prologue, localStatic, remoteStatic, psk, random, null)

    private val symmetric = SymmetricState(pattern.protocolName)
    private var localEphemeral: KeyPair? = null
    private var remoteEphemeral: ByteArray? = null
    private var remoteStaticKey: ByteArray? = remoteStatic
    private var messageIndex = 0

    init {
        require(pattern.usesPsk == (psk != null)) { "A psk is required exactly by the psk patterns" }
        require(psk == null || psk.size == 32) { "A psk is 32 bytes" }
        symmetric.mixHash(prologue)
        // Pre-messages: the initiator's keys first, then the responder's.
        for (token in pattern.initiatorPreMessage) preMessageKey(token, ofInitiator = true)
        for (token in pattern.responderPreMessage) preMessageKey(token, ofInitiator = false)
    }

    private fun preMessageKey(token: String, ofInitiator: Boolean) {
        check(token == "s")
        val key = if (ofInitiator == initiator) localStatic.publicKey else requireNotNull(remoteStaticKey) { "The peer's static key is required" }
        symmetric.mixHash(key)
    }

    val isComplete: Boolean get() = messageIndex == pattern.messages.size

    /** True when this side writes the next handshake message. */
    val isMyTurn: Boolean get() = !isComplete && (messageIndex % 2 == 0) == initiator

    fun writeMessage(payload: ByteArray = ByteArray(0)): ByteArray {
        check(isMyTurn) { "Not this side's turn" }
        val out = java.io.ByteArrayOutputStream()
        for (token in pattern.messages[messageIndex]) {
            when (token) {
                "e" -> {
                    val e = fixedEphemeral ?: KeyPair.generate(random)
                    localEphemeral = e
                    out.write(e.publicKey)
                    symmetric.mixHash(e.publicKey)
                    if (pattern.usesPsk) symmetric.mixKey(e.publicKey)
                }
                "s" -> out.write(symmetric.encryptAndHash(localStatic.publicKey))
                "psk" -> symmetric.mixKeyAndHash(psk!!)
                else -> mixDh(token)
            }
        }
        out.write(symmetric.encryptAndHash(payload))
        messageIndex++
        return out.toByteArray()
    }

    fun readMessage(message: ByteArray): ByteArray {
        check(!isComplete && !isMyTurn) { "Not the peer's turn" }
        var offset = 0
        fun take(length: Int): ByteArray {
            if (message.size - offset < length) throw CryptoFailure("Handshake message too short")
            return message.copyOfRange(offset, offset + length).also { offset += length }
        }
        for (token in pattern.messages[messageIndex]) {
            when (token) {
                "e" -> {
                    val re = take(Suite.DH_LEN)
                    remoteEphemeral = re
                    symmetric.mixHash(re)
                    if (pattern.usesPsk) symmetric.mixKey(re)
                }
                "s" -> {
                    val length = if (symmetric.hasKey) Suite.DH_LEN + Suite.TAG_LEN else Suite.DH_LEN
                    remoteStaticKey = symmetric.decryptAndHash(take(length))
                }
                "psk" -> symmetric.mixKeyAndHash(psk!!)
                else -> mixDh(token)
            }
        }
        val payload = symmetric.decryptAndHash(message.copyOfRange(offset, message.size))
        messageIndex++
        return payload
    }

    private fun mixDh(token: String) {
        val e = { requireNotNull(localEphemeral) }
        val re = { remoteEphemeral ?: throw CryptoFailure("No remote ephemeral key") }
        val rs = { remoteStaticKey ?: throw CryptoFailure("No remote static key") }
        val shared = when (token) {
            "ee" -> Suite.dh(e(), re())
            "ss" -> Suite.dh(localStatic, rs())
            // es: the initiator's ephemeral with the responder's static; se: the initiator's static with the responder's ephemeral.
            "es" -> if (initiator) Suite.dh(e(), rs()) else Suite.dh(localStatic, re())
            "se" -> if (initiator) Suite.dh(localStatic, re()) else Suite.dh(e(), rs())
            else -> error("Unknown token $token")
        }
        symmetric.mixKey(shared)
        shared.fill(0)
    }

    /**
     * Overwrites what the handshake holds: the ephemeral key, the psk, the symmetric state. After [split], or when the
     * handshake fails; the handshake is unusable afterwards.
     */
    fun destroy() {
        localEphemeral?.destroy()
        psk?.fill(0)
        symmetric.destroy()
    }

    /** After the last message: the transport ciphers, in this side's directions. */
    fun split(): NoiseTransport {
        check(isComplete) { "Handshake not finished" }
        val (c1, c2) = symmetric.split()
        localEphemeral?.destroy()
        psk?.fill(0)
        val rs = remoteStaticKey ?: throw CryptoFailure("No remote static key")
        return if (initiator) NoiseTransport(c1, c2, symmetric.hash, rs) else NoiseTransport(c2, c1, symmetric.hash, rs)
    }
}
