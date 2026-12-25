package app.omp.collab.storage

/**
 * Versioned binary envelope around AES-GCM ciphertext:
 *
 * `magic(4) | version(1) | ivLength(1) | iv(12) | ciphertext+tag`
 *
 * The magic, version, and IV length are authenticated as AAD by both cipher implementations.
 */
object CollabEnvelope {
    const val VERSION: Byte = 1
    const val IV_SIZE = 12
    const val TAG_BITS = 128
    const val TAG_BYTES = TAG_BITS / 8

    private const val MAGIC_SIZE = 4
    private const val HEADER_SIZE = MAGIC_SIZE + 1 + 1 + IV_SIZE
    const val MIN_SIZE = HEADER_SIZE + TAG_BYTES

    private val MAGIC = byteArrayOf(0x4F, 0x4D, 0x50, 0x43) // "OMPC"

    class Parsed(val version: Byte, val iv: ByteArray, val ciphertext: ByteArray)

    fun aad(version: Byte): ByteArray {
        val aad = ByteArray(MAGIC_SIZE + 2)
        MAGIC.copyInto(aad, 0)
        aad[MAGIC_SIZE] = version
        aad[MAGIC_SIZE + 1] = IV_SIZE.toByte()
        return aad
    }

    fun pack(iv: ByteArray, ciphertext: ByteArray, version: Byte = VERSION): ByteArray {
        require(iv.size == IV_SIZE) { "IV must be $IV_SIZE bytes" }
        require(ciphertext.size >= TAG_BYTES) { "Ciphertext must include a GCM tag" }
        val out = ByteArray(HEADER_SIZE + ciphertext.size)
        MAGIC.copyInto(out, 0)
        out[MAGIC_SIZE] = version
        out[MAGIC_SIZE + 1] = IV_SIZE.toByte()
        iv.copyInto(out, MAGIC_SIZE + 2)
        ciphertext.copyInto(out, HEADER_SIZE)
        return out
    }

    fun parse(envelope: ByteArray): Parsed {
        if (envelope.size < MIN_SIZE) {
            throw CollabCryptoException("Collab storage data is damaged or incomplete.")
        }
        for (i in MAGIC.indices) {
            if (envelope[i] != MAGIC[i]) {
                throw CollabCryptoException("Collab storage data has an unknown format.")
            }
        }
        val version = envelope[MAGIC_SIZE]
        if (version != VERSION) {
            throw CollabCryptoException(
                "Unsupported collab storage version: ${version.toInt() and 0xFF}.",
            )
        }
        val ivLength = envelope[MAGIC_SIZE + 1].toInt() and 0xFF
        if (ivLength != IV_SIZE) {
            throw CollabCryptoException("Collab storage data has an invalid IV length.")
        }
        val ivStart = MAGIC_SIZE + 2
        val iv = envelope.copyOfRange(ivStart, ivStart + IV_SIZE)
        val ciphertext = envelope.copyOfRange(HEADER_SIZE, envelope.size)
        if (ciphertext.size < TAG_BYTES) {
            throw CollabCryptoException("Collab storage data is damaged or incomplete.")
        }
        return Parsed(version = version, iv = iv, ciphertext = ciphertext)
    }
}
