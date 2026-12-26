package app.collab.storage

import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.Files
import java.nio.file.StandardCopyOption

/**
 * Encrypted, whole-file storage in the app's private directory.
 *
 * Plaintext is encrypted before any file is opened, so neither the target file nor the temporary
 * file ever contains plaintext. Writes go to a temporary file in the same directory, are synced,
 * and atomically renamed over the target. Failures leave the previous file untouched and never
 * fall back to plaintext.
 */
class EncryptedFileStore(
    private val file: File,
    private val cipher: CollabCipher,
) {
    fun readPlaintext(): ByteArray? {
        val target = file.absoluteFile
        if (!target.exists()) return null
        val encrypted = try {
            target.readBytes()
        } catch (e: IOException) {
            throw CollabStorageException("Could not read saved collab data.", e)
        } catch (e: SecurityException) {
            throw CollabStorageException("Could not read saved collab data.", e)
        }
        return try {
            cipher.decrypt(encrypted)
        } catch (e: CollabCryptoException) {
            throw CollabStorageException("Could not decrypt saved collab data.", e)
        }
    }

    fun writePlaintext(plaintext: ByteArray) {
        val encrypted = try {
            cipher.encrypt(plaintext)
        } catch (e: CollabCryptoException) {
            throw CollabStorageException("Could not encrypt collab data.", e)
        }
        val target = file.absoluteFile
        val parent = target.parentFile
            ?: throw CollabStorageException("Collab storage folder is missing.")
        if (!parent.exists() && !parent.mkdirs() && !parent.exists()) {
            throw CollabStorageException("Could not create collab storage folder.")
        }
        val temp = File(parent, "${target.name}.tmp")
        var committed = false
        try {
            FileOutputStream(temp).use { out ->
                out.write(encrypted)
                out.flush()
                out.fd.sync()
            }
            try {
                Files.move(
                    temp.toPath(),
                    target.toPath(),
                    StandardCopyOption.ATOMIC_MOVE,
                    StandardCopyOption.REPLACE_EXISTING,
                )
            } catch (e: AtomicMoveNotSupportedException) {
                if (!temp.renameTo(target)) throw e
            }
            committed = true
        } catch (e: IOException) {
            throw CollabStorageException("Could not save collab data.", e)
        } catch (e: SecurityException) {
            throw CollabStorageException("Could not save collab data.", e)
        } finally {
            if (!committed) {
                try {
                    temp.delete()
                } catch (_: SecurityException) {
                    // Best-effort cleanup of the encrypted temporary file.
                }
            }
        }
    }
}
