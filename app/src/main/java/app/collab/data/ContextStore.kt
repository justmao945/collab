package app.collab.data

import app.collab.db.ContextCheckpointEntity
import app.collab.db.ContextDao
import app.collab.db.ContextEventEntity
import app.collab.db.TransactionRunner
import app.collab.director.ContextRepair
import app.collab.director.ModelMessageCodec
import app.collab.model.ModelMessage
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

data class LoadedContext(
    val messages: List<ModelMessage>,
    val digest: String?,
    val lastPromptTokens: Long,
    val eventCount: Int,
)

/** Bounded persisted-context corruption error; never includes raw stored message payloads. */
class ContextCorruptionException(message: String) : Exception(message)

/**
 * Encrypted canonical Director context: one checkpoint plus an event tail. Visible timeline
 * messages are stored separately and are never compacted or deleted by context management.
 */
class ContextStore(
    private val dao: ContextDao,
    private val transactions: TransactionRunner,
    private val decodeCheckpoint: (String) -> List<ModelMessage> = ::decodeContextCheckpoint,
    private val clock: () -> Long = System::currentTimeMillis,
) {
    private val mutex = Mutex()

    /**
     * Non-null localIds known to belong to the current checkpoint. Guarded by [mutex].
     * The event tail is intentionally not cached; its unique DB index remains the tail guard.
     */
    private var checkpointLocalIds: Set<String>? = null

    suspend fun load(): LoadedContext = mutex.withLock { loadLocked() }

    /** Loads, repairs orphan/incomplete tool calls, and persists the repair when it changed. */
    suspend fun loadRepairedAndPersist(): LoadedContext = mutex.withLock {
        val loaded = loadLocked()
        val repair = ContextRepair.repair(loaded.messages)
        if (!repair.changed) return@withLock loaded
        saveCheckpointLocked(
            messages = repair.messages,
            digest = loaded.digest,
            lastPromptTokens = loaded.lastPromptTokens,
        )
        LoadedContext(
            messages = repair.messages,
            digest = loaded.digest,
            lastPromptTokens = loaded.lastPromptTokens,
            eventCount = 0,
        )
    }

    /**
     * Appends one canonical message as a tail event. Messages with a non-null localId are
     * idempotent across checkpoint + tail, so retried prompts/tool calls cannot duplicate.
     */
    suspend fun append(message: ModelMessage): Boolean = mutex.withLock {
        val localId = message.localId
        val knownCheckpointIds = cachedCheckpointLocalIdsLocked()
        if (localId != null && localId in knownCheckpointIds) return@withLock false
        val rowId = dao.insertEvent(
            ContextEventEntity(
                localId = localId,
                messageJson = ModelMessageCodec.encode(message),
                createdAt = message.createdAt.takeIf { it > 0 } ?: clock(),
            ),
        )
        rowId != -1L
    }

    /** Writes a new checkpoint and drops the tail that it supersedes. */
    suspend fun saveCheckpoint(
        messages: List<ModelMessage>,
        digest: String?,
        lastPromptTokens: Long,
    ) = mutex.withLock {
        saveCheckpointLocked(messages, digest, lastPromptTokens)
    }

    suspend fun updatePromptTokens(tokens: Long) = mutex.withLock {
        val existing = dao.getCheckpoint()
        val checkpoint = existing ?: ContextCheckpointEntity(updatedAt = clock())
        dao.putCheckpoint(
            checkpoint.copy(
                lastPromptTokens = tokens.coerceAtLeast(0),
                updatedAt = clock(),
            ),
        )
        if (existing == null) checkpointLocalIds = emptySet()
    }

    suspend fun clear() = mutex.withLock {
        transactions.run {
            dao.putCheckpoint(
                ContextCheckpointEntity(
                    id = 1,
                    messagesJson = "[]",
                    digest = null,
                    lastPromptTokens = 0,
                    updatedAt = clock(),
                ),
            )
            dao.deleteAllEvents()
        }
        checkpointLocalIds = emptySet()
    }

    private suspend fun cachedCheckpointLocalIdsLocked(): Set<String> {
        checkpointLocalIds?.let { return it }
        val checkpoint = dao.getCheckpoint()
        val ids = checkpoint?.let { decodeCheckpoint(it.messagesJson) }
            ?.mapNotNull { it.localId }
            ?.toSet()
            .orEmpty()
        checkpointLocalIds = ids
        return ids
    }

    private suspend fun loadLocked(): LoadedContext {
        checkpointLocalIds = null
        val checkpoint = dao.getCheckpoint()
        val checkpointMessages = checkpoint?.let { decodeCheckpoint(it.messagesJson) }.orEmpty()
        checkpointLocalIds = checkpointMessages.mapNotNull { it.localId }.toSet()
        val events = dao.getEvents()
        val seen = checkpointMessages.mapNotNull { it.localId }.toMutableSet()
        val tail = mutableListOf<ModelMessage>()
        for (event in events) {
            val message = try {
                ModelMessageCodec.decode(event.messageJson)
            } catch (_: Exception) {
                throw ContextCorruptionException(
                    "Director context event is malformed; local chat is preserved.",
                )
            }
            val localId = message.localId
            if (localId != null && !seen.add(localId)) continue
            tail += message
        }
        return LoadedContext(
            messages = checkpointMessages + tail,
            digest = checkpoint?.digest,
            lastPromptTokens = checkpoint?.lastPromptTokens ?: 0L,
            eventCount = events.size,
        )
    }

    private suspend fun saveCheckpointLocked(
        messages: List<ModelMessage>,
        digest: String?,
        lastPromptTokens: Long,
    ) {
        val encoded = messages.map { ModelMessageCodec.encode(it) }
        val messagesJson = buildString {
            append('[')
            encoded.forEachIndexed { index, item ->
                if (index > 0) append(',')
                append(item)
            }
            append(']')
        }
        transactions.run {
            dao.putCheckpoint(
                ContextCheckpointEntity(
                    id = 1,
                    messagesJson = messagesJson,
                    digest = digest,
                    lastPromptTokens = lastPromptTokens.coerceAtLeast(0),
                    updatedAt = clock(),
                ),
            )
            dao.deleteAllEvents()
        }
        checkpointLocalIds = messages.mapNotNull { it.localId }.toSet()
    }
}

/** Decodes persisted checkpoint messages; malformed bytes surface a bounded corruption error. */
internal fun decodeContextCheckpoint(json: String): List<ModelMessage> {
    val array = try {
        ModelMessageCodec.StorageJson.parseToJsonElement(json)
    } catch (_: Exception) {
        throw ContextCorruptionException(
            "Director context checkpoint is malformed; local chat is preserved.",
        )
    }
    val list = array as? kotlinx.serialization.json.JsonArray
        ?: throw ContextCorruptionException(
            "Director context checkpoint is malformed; local chat is preserved.",
        )
    return list.map { element ->
        try {
            ModelMessageCodec.StorageJson.decodeFromJsonElement(
                ModelMessage.serializer(),
                element,
            )
        } catch (_: Exception) {
            throw ContextCorruptionException(
                "Director context checkpoint contains an invalid message; local chat is preserved.",
            )
        }
    }
}
