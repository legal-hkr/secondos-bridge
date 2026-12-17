package sh.hnet.secondos.protocol.crypto

import org.bouncycastle.crypto.digests.SHA256Digest
import org.bouncycastle.crypto.generators.HKDFBytesGenerator
import org.bouncycastle.crypto.macs.HMac
import org.bouncycastle.crypto.modes.ChaCha20Poly1305
import org.bouncycastle.crypto.params.AEADParameters
import org.bouncycastle.crypto.params.HKDFParameters
import org.bouncycastle.crypto.params.KeyParameter
import org.bouncycastle.math.ec.rfc7748.X25519
import java.security.SecureRandom

/** Thrown when a peer's message fails a cryptographic check: a bad tag, a bad key, a failed proof. */
class CryptoFailure(message: String, cause: Throwable? = null) : Exception(message, cause)

/** An X25519 key pair; [privateKey] never leaves the device except wrapped by the platform's key store. */
class KeyPair(privateKey: ByteArray, val publicKey: ByteArray) {
    private val secret = privateKey

    @Volatile private var destroyed = false

    init {
        require(privateKey.size == X25519.SCALAR_SIZE && publicKey.size == X25519.POINT_SIZE)
    }

    /**
     * The private key. A destroyed pair fails closed: a zeroed X25519 scalar clamps to a public constant, so its
     * agreements would be computable by anyone (review, 17 Dec 2026).
     */
    val privateKey: ByteArray
        get() {
            if (destroyed) throw CryptoFailure("Key destroyed")
            return secret
        }

    /** Overwrites the private key; the pair is unusable afterwards. */
    fun destroy() {
        destroyed = true
        secret.fill(0)
    }

    companion object {
        fun generate(random: SecureRandom): KeyPair {
            val private = ByteArray(X25519.SCALAR_SIZE).also { X25519.generatePrivateKey(random, it) }
            return fromPrivate(private).also { private.fill(0) }
        }

        fun fromPrivate(privateKey: ByteArray): KeyPair {
            val public = ByteArray(X25519.POINT_SIZE)
            X25519.generatePublicKey(privateKey, 0, public, 0)
            return KeyPair(privateKey.copyOf(), public)
        }
    }
}

/** The primitives of the Noise suite `25519_ChaChaPoly_SHA256`, on Bouncy Castle. */
internal object Suite {
    const val DH_LEN = 32
    const val HASH_LEN = 32
    const val KEY_LEN = 32
    const val TAG_LEN = 16

    /** X25519; an all-zero result (a low-order point from the peer) is refused. */
    fun dh(keyPair: KeyPair, publicKey: ByteArray): ByteArray {
        if (publicKey.size != DH_LEN) throw CryptoFailure("Bad public key length")
        val out = ByteArray(DH_LEN)
        if (!X25519.calculateAgreement(keyPair.privateKey, 0, publicKey, 0, out, 0)) throw CryptoFailure("Low-order public key")
        return out
    }

    fun hash(vararg parts: ByteArray): ByteArray {
        val digest = SHA256Digest()
        for (part in parts) digest.update(part, 0, part.size)
        return ByteArray(HASH_LEN).also { digest.doFinal(it, 0) }
    }

    fun hmac(key: ByteArray, vararg parts: ByteArray): ByteArray {
        val mac = HMac(SHA256Digest())
        mac.init(KeyParameter(key))
        for (part in parts) mac.update(part, 0, part.size)
        return ByteArray(HASH_LEN).also { mac.doFinal(it, 0) }
    }

    /** Noise's HKDF: [count] outputs (2 or 3) from the chaining key and the input key material. */
    fun noiseHkdf(chainingKey: ByteArray, ikm: ByteArray, count: Int): List<ByteArray> {
        val tempKey = hmac(chainingKey, ikm)
        val outputs = ArrayList<ByteArray>(count)
        var previous = ByteArray(0)
        for (i in 1..count) {
            previous = hmac(tempKey, previous, byteArrayOf(i.toByte()))
            outputs += previous
        }
        tempKey.fill(0)
        return outputs
    }

    /** RFC 5869 HKDF-SHA256 for the app's own derivations (pairing keys), outside Noise. */
    fun hkdf(ikm: ByteArray, salt: String, info: String, length: Int = KEY_LEN): ByteArray {
        val generator = HKDFBytesGenerator(SHA256Digest())
        generator.init(HKDFParameters(ikm, salt.encodeToByteArray(), info.encodeToByteArray()))
        return ByteArray(length).also { generator.generateBytes(it, 0, length) }
    }

    fun encrypt(key: ByteArray, nonce: Long, ad: ByteArray, plaintext: ByteArray): ByteArray =
        aead(true, key, nonce, ad, plaintext)

    fun decrypt(key: ByteArray, nonce: Long, ad: ByteArray, ciphertext: ByteArray): ByteArray {
        if (ciphertext.size < TAG_LEN) throw CryptoFailure("Ciphertext too short")
        return aead(false, key, nonce, ad, ciphertext)
    }

    private fun aead(encrypt: Boolean, key: ByteArray, nonce: Long, ad: ByteArray, input: ByteArray): ByteArray {
        val cipher = ChaCha20Poly1305()
        cipher.init(encrypt, AEADParameters(KeyParameter(key), TAG_LEN * 8, nonceBytes(nonce), ad))
        val out = ByteArray(cipher.getOutputSize(input.size))
        try {
            val written = cipher.processBytes(input, 0, input.size, out, 0)
            cipher.doFinal(out, written)
        } catch (e: org.bouncycastle.crypto.InvalidCipherTextException) {
            throw CryptoFailure("Authentication failed", e)
        }
        return out
    }

    /** ChaChaPoly's nonce in Noise: 32 zero bits, then the counter as 64 bits little-endian. */
    private fun nonceBytes(n: Long) = ByteArray(12).also { for (i in 0 until 8) it[4 + i] = (n ushr (8 * i)).toByte() }
}

/** Compares secrets in time that doesn't depend on where they differ. */
internal fun constantTimeEquals(a: ByteArray, b: ByteArray): Boolean {
    if (a.size != b.size) return false
    var diff = 0
    for (i in a.indices) diff = diff or (a[i].toInt() xor b[i].toInt())
    return diff == 0
}
