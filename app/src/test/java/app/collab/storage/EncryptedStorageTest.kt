package app.collab.storage

import app.collab.CollabEntry
import app.collab.R
import app.collab.data.EncryptedCollabRepository
import java.io.File
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class EncryptedStorageTest {
    @get:Rule
    val tempFolder = TemporaryFolder()

    @Test
    fun jvmCipher_roundTripsUsesRandomIvAndHidesPlaintext() {
        val cipher = JvmAesGcmCipher(newKey())
        val url = "https://example.com/session/a%2Fb?q=1&q=2#room%2Fone#two"
        val plaintext = """[{"url":"$url"}]""".toByteArray()

        val first = cipher.encrypt(plaintext)
        val second = cipher.encrypt(plaintext)

        assertFalse(first.contentEquals(second))
        val parsedFirst = CollabEnvelope.parse(first)
        val parsedSecond = CollabEnvelope.parse(second)
        assertEquals(CollabEnvelope.VERSION, parsedFirst.version)
        assertEquals(CollabEnvelope.IV_SIZE, parsedFirst.iv.size)
        assertFalse(parsedFirst.iv.contentEquals(parsedSecond.iv))
        assertFalse(first.containsBytes(url.toByteArray()))
        assertArrayEquals(plaintext, cipher.decrypt(first))
        assertArrayEquals(plaintext, cipher.decrypt(second))
    }

    @Test
    fun jvmCipher_failsOnWrongKeyAndTamperedOrTruncatedEnvelope() {
        val cipher = JvmAesGcmCipher(newKey())
        val plaintext = "secret collab payload".toByteArray()
        val envelope = cipher.encrypt(plaintext)

        val wrongKey = JvmAesGcmCipher(newKey())
        assertTrue(runCatching { wrongKey.decrypt(envelope) }.exceptionOrNull() is CollabCryptoException)

        // magic, version, IV length, IV, ciphertext, and GCM tag are all authenticated/validated.
        val tamperPositions = listOf(
            0,
            3,
            4,
            5,
            6,
            CollabEnvelope.IV_SIZE + 6,
            envelope.size / 2,
            envelope.lastIndex,
        )
        for (position in tamperPositions) {
            val tampered = envelope.copyOf()
            tampered[position] = (tampered[position].toInt() xor 0x01).toByte()
            assertTrue(
                "Tampered byte $position should fail",
                runCatching { cipher.decrypt(tampered) }.exceptionOrNull() is CollabCryptoException,
            )
        }

        val truncatedTag = envelope.copyOf(envelope.size - 1)
        assertTrue(
            runCatching { cipher.decrypt(truncatedTag) }.exceptionOrNull() is CollabCryptoException,
        )
        val truncatedHeader = envelope.copyOf(10)
        assertTrue(
            runCatching { cipher.decrypt(truncatedHeader) }.exceptionOrNull() is CollabCryptoException,
        )
    }

    @Test
    fun repository_roundTripsEncryptedFileWithExactRawUrls() = runTest {
        val file = File(tempFolder.root, "entries.enc")
        val repository = EncryptedCollabRepository(
            file = file,
            cipher = JvmAesGcmCipher(newKey()),
            ioDispatcher = Dispatchers.Unconfined,
        )
        val entries = listOf(
            CollabEntry(
                id = "11111111-1111-1111-1111-111111111111",
                url = "https://example.com/session/a%2Fb?q=1&q=2&q=1#room%2Fone#two",
                customName = "Encoded room",
                pageTitle = "Encoded Room",
                createdAt = 1_000L,
                lastOpenedAt = 2_000L,
                lastSeenAt = 3_000L,
            ),
            CollabEntry(
                id = "22222222-2222-2222-2222-222222222222",
                url = "https://example.com/\u8def\u5f84/\u4f1a\u8bdd?\u952e=\u4e00&\u952e=\u4e8c#\u623f\u95f4%2F\u7532#\u4e59",
                createdAt = 4_000L,
            ),
        )

        repository.save(entries)
        assertTrue(file.isFile)

        val rawFile = file.readBytes()
        assertTrue(rawFile.size >= CollabEnvelope.MIN_SIZE)
        for (entry in entries) {
            assertFalse(rawFile.containsBytes(entry.url.toByteArray()))
        }
        assertFalse(rawFile.containsBytes("createdAt".toByteArray()))
        assertFalse(rawFile.containsBytes("example.com".toByteArray()))

        val loaded = repository.load()
        assertEquals(entries, loaded)
        assertEquals(entries.map { it.url }, loaded.map { it.url })

        val reopened = EncryptedCollabRepository(
            file = file,
            cipher = JvmAesGcmCipher(newKey()),
            ioDispatcher = Dispatchers.Unconfined,
        )
        assertTrue(runCatching { reopened.load() }.exceptionOrNull() is CollabStorageException)

        assertEquals(listOf(file.name), tempFolder.root.listFiles()!!.map { it.name })
    }

    @Test
    fun repository_missingFileReturnsEmptyList() = runTest {
        val repository = EncryptedCollabRepository(
            file = File(tempFolder.root, "missing.enc"),
            cipher = JvmAesGcmCipher(newKey()),
            ioDispatcher = Dispatchers.Unconfined,
        )
        assertTrue(repository.load().isEmpty())
    }

    @Test
    fun repository_failsClosedOnTamperedWrongKeyAndPlaintextFiles() = runTest {
        val file = File(tempFolder.root, "entries.enc")
        val key = newKey()
        val cipher = JvmAesGcmCipher(key)
        val repository = EncryptedCollabRepository(file, cipher, Dispatchers.Unconfined)
        repository.save(
            listOf(
                CollabEntry(
                    id = "id-1",
                    url = "https://example.com/session#room",
                    createdAt = 1L,
                ),
            ),
        )
        val validBytes = file.readBytes()

        val tampered = validBytes.copyOf()
        tampered[tampered.lastIndex] = (tampered[tampered.lastIndex].toInt() xor 0x01).toByte()
        file.writeBytes(tampered)
        val tamperError = runCatching { repository.load() }.exceptionOrNull()
        assertTrue(tamperError is CollabStorageException)
        assertEquals(R.string.error_decrypt_links_failed, (tamperError as CollabStorageException).resId)
        assertArrayEquals(tampered, file.readBytes())

        file.writeBytes(validBytes)
        val wrongKeyRepository = EncryptedCollabRepository(
            file,
            JvmAesGcmCipher(newKey()),
            Dispatchers.Unconfined,
        )
        val wrongKeyError = runCatching { wrongKeyRepository.load() }.exceptionOrNull()
        assertTrue(wrongKeyError is CollabStorageException)
        assertEquals(R.string.error_decrypt_links_failed, (wrongKeyError as CollabStorageException).resId)
        assertArrayEquals(validBytes, file.readBytes())

        val plaintextJson = """[{"id":"id-1","url":"https://example.com/session#room","createdAt":1}]"""
            .toByteArray()
        file.writeBytes(plaintextJson)
        val plaintextError = runCatching { repository.load() }.exceptionOrNull()
        assertTrue(plaintextError is CollabStorageException)
        assertEquals(R.string.error_decrypt_links_failed, (plaintextError as CollabStorageException).resId)
        assertArrayEquals(plaintextJson, file.readBytes())

        assertEquals(listOf(file.name), tempFolder.root.listFiles()!!.map { it.name })
    }

    @Test
    fun repository_failedEncryptLeavesExistingFileUntouched() = runTest {
        val file = File(tempFolder.root, "entries.enc")
        val originalEntries = listOf(
            CollabEntry(
                id = "id-1",
                url = "https://example.com/session#room",
                createdAt = 1L,
            ),
        )
        val workingRepository = EncryptedCollabRepository(
            file,
            JvmAesGcmCipher(newKey()),
            Dispatchers.Unconfined,
        )
        workingRepository.save(originalEntries)
        val originalBytes = file.readBytes()

        val failingCipher = object : CollabCipher {
            override fun encrypt(plaintext: ByteArray): ByteArray =
                throw CollabCryptoException("simulated keystore failure")

            override fun decrypt(envelope: ByteArray): ByteArray =
                throw CollabCryptoException("simulated keystore failure")
        }
        val failingRepository = EncryptedCollabRepository(
            file,
            failingCipher,
            Dispatchers.Unconfined,
        )
        val error = runCatching {
            failingRepository.save(
                listOf(originalEntries.single().copy(customName = "changed")),
            )
        }.exceptionOrNull()
        assertTrue(error is CollabStorageException)
        assertEquals(R.string.error_encrypt_links_failed, (error as CollabStorageException).resId)
        assertArrayEquals(originalBytes, file.readBytes())
        assertEquals(listOf(file.name), tempFolder.root.listFiles()!!.map { it.name })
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
