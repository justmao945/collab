package app.collab.storage

import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/**
 * Production cipher backed by a non-exportable Android Keystore AES key.
 *
 * Android Keystore generates a fresh random IV for every encryption (the key requires randomized
 * encryption) and the IV is stored in the authenticated envelope header. The key material itself
 * is never read into application memory.
 */
class AndroidKeystoreCipher(
    private val alias: String = DEFAULT_KEY_ALIAS,
) : CollabCipher {
    override fun encrypt(plaintext: ByteArray): ByteArray {
        return try {
            val key = getOrCreateKey()
            val cipher = Cipher.getInstance(CollabCipher.TRANSFORMATION)
            // No IV parameter: Android Keystore generates a random IV for AES/GCM.
            cipher.init(Cipher.ENCRYPT_MODE, key)
            val iv = cipher.iv
                ?: throw CollabCryptoException("Android keystore did not provide an IV.")
            cipher.updateAAD(CollabEnvelope.aad(CollabEnvelope.VERSION))
            val ciphertext = cipher.doFinal(plaintext)
            CollabEnvelope.pack(iv = iv, ciphertext = ciphertext)
        } catch (e: CollabCryptoException) {
            throw e
        } catch (e: Exception) {
            throw CollabCryptoException("Couldn't encrypt collab data with Android Keystore.", e)
        }
    }

    override fun decrypt(envelope: ByteArray): ByteArray {
        val parsed = CollabEnvelope.parse(envelope)
        return try {
            val key = getExistingKey()
            val cipher = Cipher.getInstance(CollabCipher.TRANSFORMATION)
            cipher.init(
                Cipher.DECRYPT_MODE,
                key,
                GCMParameterSpec(CollabEnvelope.TAG_BITS, parsed.iv),
            )
            cipher.updateAAD(CollabEnvelope.aad(parsed.version))
            cipher.doFinal(parsed.ciphertext)
        } catch (e: CollabCryptoException) {
            throw e
        } catch (e: Exception) {
            throw CollabCryptoException(
                "Couldn't decrypt collab data. The key is wrong or the data was tampered with.",
                e,
            )
        }
    }

    @Synchronized
    private fun getOrCreateKey(): SecretKey {
        val keyStore = loadKeyStore()
        val existing = keyStore.getKey(alias, null)
        if (existing is SecretKey) return existing
        if (existing != null) {
            throw CollabCryptoException("The collab keystore entry is not an AES key.")
        }
        val generator = KeyGenerator.getInstance(
            KeyProperties.KEY_ALGORITHM_AES,
            ANDROID_KEYSTORE,
        )
        val spec = KeyGenParameterSpec.Builder(
            alias,
            KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT,
        )
            .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
            .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
            .setKeySize(KEY_SIZE_BITS)
            .setRandomizedEncryptionRequired(true)
            .build()
        generator.init(spec)
        return generator.generateKey()
    }

    private fun getExistingKey(): SecretKey {
        val existing = loadKeyStore().getKey(alias, null)
        return existing as? SecretKey
            ?: throw CollabCryptoException(
                "The collab encryption key is missing from Android Keystore.",
            )
    }

    private fun loadKeyStore(): KeyStore =
        KeyStore.getInstance(ANDROID_KEYSTORE).apply { load(null) }

    companion object {
        const val DEFAULT_KEY_ALIAS = "collab_entries_master_key"
        const val DB_PASSPHRASE_KEY_ALIAS = "collab_db_passphrase_key"
        /** Keystore alias for encrypted Director provider API keys; retained name preserves saved keys. */
        const val KIMI_API_KEY_ALIAS = "collab_kimi_api_key"

        private const val ANDROID_KEYSTORE = "AndroidKeyStore"
        private const val KEY_SIZE_BITS = 256

        /** Deletes a non-exportable key entry. Used only for an explicit local-data reset. */
        fun deleteKey(alias: String) {
            val keyStore = KeyStore.getInstance(ANDROID_KEYSTORE).apply { load(null) }
            if (keyStore.containsAlias(alias)) {
                keyStore.deleteEntry(alias)
            }
        }
    }
}
