package app.collab.storage

import java.io.File
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class CryptoPassphraseTest {
    @get:Rule
    val tempFolder = TemporaryFolder()

    @Test
    fun envelopeRoundTripsWithRandomIvHidesPlaintextAndRejectsTampering() {
        val cipher = JvmAesGcmCipher(newKey())
        val plaintext = "secret document and API key material".toByteArray()
        val first = cipher.encrypt(plaintext)
        val second = cipher.encrypt(plaintext)
        assertFalse(first.contentEquals(second))
        val parsed = CollabEnvelope.parse(first)
        assertEquals(CollabEnvelope.VERSION, parsed.version)
        assertEquals(CollabEnvelope.IV_SIZE, parsed.iv.size)
        assertFalse(first.containsBytes("secret document".toByteArray()))
        assertArrayEquals(plaintext, cipher.decrypt(first))
        assertArrayEquals(plaintext, cipher.decrypt(second))

        val wrongKey = JvmAesGcmCipher(newKey())
        assertTrue(runCatching { wrongKey.decrypt(first) }.exceptionOrNull() is CollabCryptoException)
        for (position in listOf(0, 3, 4, 5, 6, 18, first.lastIndex)) {
            val tampered = first.copyOf()
            tampered[position] = (tampered[position].toInt() xor 0x01).toByte()
            assertTrue(
                "Tampering at $position must fail authentication",
                runCatching { cipher.decrypt(tampered) }.exceptionOrNull() is CollabCryptoException,
            )
        }
        assertTrue(runCatching { cipher.decrypt(first.copyOf(first.size - 1)) }.exceptionOrNull() is CollabCryptoException)
        assertTrue(runCatching { cipher.decrypt(plaintext) }.exceptionOrNull() is CollabCryptoException)
    }

    @Test
    fun passphraseIsRandomWrappedAndSurvivesRestart() {
        val file = File(tempFolder.root, DbPassphraseStore.FILE_NAME)
        val cipher = JvmAesGcmCipher(newKey())
        val store = DbPassphraseStore(file, cipher)

        val first = store.loadOrCreate()
        assertEquals(32, first.size)
        assertFalse(file.readBytes().containsBytes(first))
        assertFalse(file.readBytes().containsBytes("SQLite".toByteArray()))
        val second = DbPassphraseStore(file, cipher).loadOrCreate()
        assertArrayEquals(first, second)

        store.reset()
        assertFalse(file.exists())
        val fresh = store.loadOrCreate()
        assertEquals(32, fresh.size)
        assertFalse("reset must generate a new passphrase", fresh.contentEquals(first))
    }

    @Test
    fun corruptedOrWrongKeyPassphraseFailsClosed() {
        val file = File(tempFolder.root, DbPassphraseStore.FILE_NAME)
        val cipher = JvmAesGcmCipher(newKey())
        DbPassphraseStore(file, cipher).loadOrCreate()
        val original = file.readBytes()

        assertTrue(
            runCatching { DbPassphraseStore(file, JvmAesGcmCipher(newKey())).loadOrCreate() }
                .exceptionOrNull() is DatabaseKeyException,
        )
        assertEquals(original.toList(), file.readBytes().toList())

        val tampered = original.copyOf()
        tampered[tampered.lastIndex] = (tampered[tampered.lastIndex].toInt() xor 0x01).toByte()
        file.writeBytes(tampered)
        assertTrue(
            runCatching { DbPassphraseStore(file, cipher).loadOrCreate() }
                .exceptionOrNull() is DatabaseKeyException,
        )

        file.writeBytes("plaintext passphrase".toByteArray())
        assertTrue(
            runCatching { DbPassphraseStore(file, cipher).loadOrCreate() }
                .exceptionOrNull() is DatabaseKeyException,
        )
    }

    @Test
    fun secretBoxWrapsApiKeyAndFailsClosedWhenUnreadable() {
        val cipher = JvmAesGcmCipher(newKey())
        val box = SecretBox(cipher)
        val wrapped = box.wrap("kimi-secret-key-123")
        assertFalse(wrapped.contains("kimi-secret-key-123"))
        assertEquals("kimi-secret-key-123", box.unwrapOrNull(wrapped))
        assertNull(SecretBox(JvmAesGcmCipher(newKey())).unwrapOrNull(wrapped))
        assertNull(box.unwrapOrNull("not-base64"))
        assertNull(box.unwrapOrNull(""))
    }

    private fun newKey(): SecretKey {
        val generator = KeyGenerator.getInstance("AES")
        generator.init(256)
        return generator.generateKey()
    }

    private fun ByteArray.containsBytes(needle: ByteArray): Boolean {
        if (needle.isEmpty()) return true
        if (needle.size > size) return false
        outer@ for (start in 0..size - needle.size) {
            for (offset in needle.indices) {
                if (this[start + offset] != needle[offset]) continue@outer
            }
            return true
        }
        return false
    }
}
