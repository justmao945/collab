package app.omp.collab.storage

/**
 * Symmetric encryption boundary for the encrypted entries file.
 *
 * Implementations encrypt the complete plaintext into a self-describing envelope and must fail
 * closed on any authentication or format error. The production implementation is backed by
 * Android Keystore; the JVM implementation exists so the envelope and repository can be tested
 * without Android.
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
