package app.collab.data

import android.content.Context
import app.collab.CollabEntry
import app.collab.R
import app.collab.storage.AndroidKeystoreCipher
import app.collab.storage.CollabCipher
import app.collab.storage.CollabStorageException
import app.collab.storage.EncryptedFileStore
import java.io.File
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.SerializationException
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.json.Json

private val CollabStorageJson = Json {
    encodeDefaults = true
    ignoreUnknownKeys = true
    explicitNulls = false
}

/**
 * Stores the complete entries JSON as a single AES-GCM encrypted file in app-private storage.
 * Production construction always uses [AndroidKeystoreCipher]; the cipher can be replaced for
 * JVM unit tests.
 */
class EncryptedCollabRepository @JvmOverloads constructor(
    file: File,
    cipher: CollabCipher,
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
    private val json: Json = CollabStorageJson,
) : CollabRepository {
    private val store = EncryptedFileStore(file, cipher)
    private val mutex = Mutex()
    private val entriesSerializer = ListSerializer(CollabEntry.serializer())

    override suspend fun load(): List<CollabEntry> = mutex.withLock {
        withContext(ioDispatcher) {
            val plaintext = store.readPlaintext() ?: return@withContext emptyList()
            val text = plaintext.toString(Charsets.UTF_8)
            try {
                json.decodeFromString(entriesSerializer, text)
            } catch (e: SerializationException) {
                throw CollabStorageException(
                    R.string.error_saved_links_damaged,
                    cause = e,
                )
            } catch (e: IllegalArgumentException) {
                throw CollabStorageException(
                    R.string.error_saved_links_damaged,
                    cause = e,
                )
            }
        }
    }

    override suspend fun save(entries: List<CollabEntry>) {
        mutex.withLock {
            withContext(ioDispatcher) {
                val text = try {
                    json.encodeToString(entriesSerializer, entries)
                } catch (e: SerializationException) {
                    throw CollabStorageException(
                        R.string.error_prepare_links_failed,
                        cause = e,
                    )
                }
                store.writePlaintext(text.toByteArray(Charsets.UTF_8))
            }
        }
    }

    companion object {
        const val FILE_NAME = "collab_entries.enc"

        fun create(context: Context): EncryptedCollabRepository =
            EncryptedCollabRepository(
                file = File(context.filesDir, FILE_NAME),
                cipher = AndroidKeystoreCipher(),
            )
    }
}
