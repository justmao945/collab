package app.collab.storage

import java.io.File
import java.security.SecureRandom
import java.util.Base64

/**
 * Random 32-byte SQLCipher passphrase wrapped by a non-exportable Android Keystore AES-GCM key.
 *
 * The passphrase is generated once, never derived from user data, never stored in saved state or
 * logs, and never written outside the authenticated envelope. If the envelope is unreadable or its
 * key is missing, [DatabaseKeyException] is thrown so the caller can fail closed and offer an
 * explicit reset instead of opening the database in plaintext.
 */
class DbPassphraseStore(
    private val file: File,
    private val cipher: CollabCipher,
    private val random: SecureRandom = SecureRandom(),
) {
    fun loadOrCreate(): ByteArray {
        val store = EncryptedFileStore(file, cipher)
        val existing = try {
            store.readPlaintext()
        } catch (e: CollabStorageException) {
            throw DatabaseKeyException("Encrypted database key could not be unwrapped.", e)
        }
        if (existing != null) {
            if (existing.size != PASSPHRASE_BYTES) {
                throw DatabaseKeyException("Encrypted database key has an invalid length.")
            }
            return existing
        }
        val passphrase = ByteArray(PASSPHRASE_BYTES).also(random::nextBytes)
        try {
            store.writePlaintext(passphrase)
        } catch (e: CollabStorageException) {
            throw DatabaseKeyException("Encrypted database key could not be saved.", e)
        }
        return passphrase
    }

    fun reset() {
        val target = file.absoluteFile
        if (target.exists() && !target.delete()) {
            throw DatabaseKeyException("Could not delete the encrypted database key.")
        }
    }

    companion object {
        const val PASSPHRASE_BYTES = 32
        const val FILE_NAME = "collab_db_passphrase.enc"
    }
}

/** Wraps small secrets (Director provider API keys) inside Android Keystore AES-GCM before DB storage. */
class SecretBox(private val cipher: CollabCipher) {
    fun wrap(plaintext: String): String {
        val envelope = cipher.encrypt(plaintext.toByteArray(Charsets.UTF_8))
        return Base64.getEncoder().encodeToString(envelope)
    }

    /** Returns null when the stored secret cannot be decrypted; callers must treat it as absent. */
    fun unwrapOrNull(wrapped: String): String? {
        return try {
            val envelope = Base64.getDecoder().decode(wrapped)
            String(cipher.decrypt(envelope), Charsets.UTF_8)
        } catch (_: Exception) {
            null
        }
    }
}
