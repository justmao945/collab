package app.omp.collab.storage

import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.Files
import java.nio.file.StandardCopyOption

/**
 * Encrypted, whole-file storage in the app's private directory.
 *
 * The plaintext is encrypted before any file is opened, so neither the target file nor the
 * temporary file ever contains plaintext. Writes go to a temporary file in the same directory,
 * are synced, and are then atomically renamed over the target. Any failure leaves the previous
 * target file untouched and is reported as [CollabStorageException]; callers never fall back to
 * plaintext.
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
            throw CollabStorageException("Couldn't read saved collab links from private storage.", e)
        } catch (e: SecurityException) {
            throw CollabStorageException("Couldn't read saved collab links from private storage.", e)
        }
        return try {
            cipher.decrypt(encrypted)
        } catch (e: CollabCryptoException) {
            throw CollabStorageException(
                "Saved collab links can't be decrypted. The data may be damaged or the encryption key changed.",
                e,
            )
        }
    }

    fun writePlaintext(plaintext: ByteArray) {
        val encrypted = try {
            cipher.encrypt(plaintext)
        } catch (e: CollabCryptoException) {
            throw CollabStorageException("Couldn't encrypt collab links before saving.", e)
        }

        val target = file.absoluteFile
        val parent = target.parentFile
            ?: throw CollabStorageException("Couldn't find the private storage folder for collab links.")
        if (!parent.exists() && !parent.mkdirs() && !parent.exists()) {
            throw CollabStorageException("Couldn't create the private storage folder for collab links.")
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
                // POSIX rename(2) on Android app storage is atomic and replaces the target.
                if (!temp.renameTo(target)) throw e
            }
            committed = true
        } catch (e: IOException) {
            throw CollabStorageException(
                "Couldn't save collab links. Previously saved data was left unchanged.",
                e,
            )
        } catch (e: SecurityException) {
            throw CollabStorageException(
                "Couldn't save collab links. Previously saved data was left unchanged.",
                e,
            )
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
