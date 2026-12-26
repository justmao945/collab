package app.collab.storage

/**
 * Symmetric encryption boundary for app-owned encrypted blobs.
 *
 * Implementations encrypt the complete plaintext into a self-describing envelope and must fail
 * closed on any authentication or format error. Production uses Android Keystore; the JVM
 * implementation exists for unit tests.
 */
interface CollabCipher {
    fun encrypt(plaintext: ByteArray): ByteArray

    fun decrypt(envelope: ByteArray): ByteArray

    companion object {
        const val TRANSFORMATION = "AES/GCM/NoPadding"
    }
}

class CollabCryptoException(message: String, cause: Throwable? = null) : Exception(message, cause)

class CollabStorageException(message: String, cause: Throwable? = null) : Exception(message, cause)

/** Raised when the encrypted local database key is missing, damaged or cannot be unwrapped. */
class DatabaseKeyException(message: String, cause: Throwable? = null) : Exception(message, cause)
