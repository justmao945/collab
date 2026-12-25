package app.omp.collab.storage

import java.security.GeneralSecurityException
import java.security.SecureRandom
import javax.crypto.Cipher
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/**
 * Plain JVM AES/GCM implementation used by unit tests. The production path uses
 * [AndroidKeystoreCipher] so the non-exportable key never enters application memory.
 */
class JvmAesGcmCipher(
    private val key: SecretKey,
    private val secureRandom: SecureRandom = SecureRandom(),
) : CollabCipher {
    override fun encrypt(plaintext: ByteArray): ByteArray {
        val iv = ByteArray(CollabEnvelope.IV_SIZE)
        secureRandom.nextBytes(iv)
        return try {
            val cipher = Cipher.getInstance(CollabCipher.TRANSFORMATION)
            cipher.init(
                Cipher.ENCRYPT_MODE,
                key,
                GCMParameterSpec(CollabEnvelope.TAG_BITS, iv),
            )
            cipher.updateAAD(CollabEnvelope.aad(CollabEnvelope.VERSION))
            val ciphertext = cipher.doFinal(plaintext)
            CollabEnvelope.pack(iv = iv, ciphertext = ciphertext)
        } catch (e: GeneralSecurityException) {
            throw CollabCryptoException("Couldn't encrypt collab data.", e)
        }
    }

    override fun decrypt(envelope: ByteArray): ByteArray {
        val parsed = CollabEnvelope.parse(envelope)
        return try {
            val cipher = Cipher.getInstance(CollabCipher.TRANSFORMATION)
            cipher.init(
                Cipher.DECRYPT_MODE,
                key,
                GCMParameterSpec(CollabEnvelope.TAG_BITS, parsed.iv),
            )
            cipher.updateAAD(CollabEnvelope.aad(parsed.version))
            cipher.doFinal(parsed.ciphertext)
        } catch (e: GeneralSecurityException) {
            throw CollabCryptoException(
                "Couldn't decrypt collab data. The key is wrong or the data was tampered with.",
                e,
            )
        }
    }
}
