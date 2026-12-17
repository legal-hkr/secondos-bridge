package sh.hnet.watch.bridge

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import sh.hnet.secondos.protocol.crypto.KeyPair
import java.io.File
import java.security.KeyStore
import java.security.SecureRandom
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/**
 * The bridge's X25519 key (LOGIKA-2 §7): Android 11's key store has no X25519, so the private key is kept encrypted by
 * an AES-256-GCM key that never leaves the key store, in the app's no-backup files. The same scheme as the phone
 * app's `KeyVault` (the two apps share no Android library: the phone's needs Android 14, the watch runs 11).
 */
class KeyVault(context: Context) {
    private val file = File(context.noBackupFilesDir, "link_key")
    private val random = SecureRandom()
    private var cached: KeyPair? = null

    @Synchronized
    fun watchKey(): KeyPair {
        cached?.let { return it }
        val key = load() ?: KeyPair.generate(random).also { save(it) }
        cached = key
        return key
    }

    /** A new key after forgetting the phone: the next QR code carries it. */
    @Synchronized
    fun reset() {
        // The pair is dropped, not overwritten: a handshake under way may still hold it (review, 17 Dec 2026)
        cached = null
        file.delete()
    }

    /**
     * The stored key, or null when there is none. A key that can't be decrypted is not silently replaced (review: a
     * passing key store error would change the device's identity for good): only when the wrapping key is gone – the
     * key store was cleared – is the file dropped; any other error is thrown, and the caller tries again later.
     */
    private fun load(): KeyPair? {
        if (!file.exists()) return null
        val store = KeyStore.getInstance(KEY_STORE).apply { load(null) }
        if (!store.containsAlias(ALIAS)) {
            file.delete()
            return null
        }
        val data = file.readBytes()
        if (data.size <= IV_SIZE) {
            file.delete()
            return null
        }
        val cipher = Cipher.getInstance(TRANSFORMATION)
        cipher.init(Cipher.DECRYPT_MODE, wrappingKey(), GCMParameterSpec(128, data, 0, IV_SIZE))
        val private = cipher.doFinal(data, IV_SIZE, data.size - IV_SIZE)
        return KeyPair.fromPrivate(private).also { private.fill(0) }
    }

    private fun save(key: KeyPair) {
        val cipher = Cipher.getInstance(TRANSFORMATION)
        cipher.init(Cipher.ENCRYPT_MODE, wrappingKey())
        val sealed = cipher.iv + cipher.doFinal(key.privateKey)
        val temp = File(file.parentFile, file.name + ".new")
        temp.writeBytes(sealed)
        if (!temp.renameTo(file)) error("Can't store the link key")
    }

    private fun wrappingKey(): SecretKey {
        val store = KeyStore.getInstance(KEY_STORE).apply { load(null) }
        (store.getKey(ALIAS, null) as? SecretKey)?.let { return it }
        val generator = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, KEY_STORE)
        generator.init(
            KeyGenParameterSpec.Builder(ALIAS, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .setKeySize(256)
                .build(),
        )
        return generator.generateKey()
    }

    private companion object {
        const val KEY_STORE = "AndroidKeyStore"
        const val ALIAS = "secondos_link"
        const val TRANSFORMATION = "AES/GCM/NoPadding"
        const val IV_SIZE = 12
    }
}
