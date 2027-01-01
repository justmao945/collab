package app.collab.data

import app.collab.db.MemoryEntity
import app.collab.net.NodeJson
import kotlinx.serialization.Serializable
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.builtins.serializer

/** Allowed memory kinds for durable phone-local Director memory. */
object MemoryKinds {
    const val FACT = "fact"
    const val DECISION = "decision"
    const val PREFERENCE = "preference"
    const val CONSTRAINT = "constraint"
    const val PROCEDURE = "procedure"
    const val ENTITY = "entity"
    val ALL = setOf(FACT, DECISION, PREFERENCE, CONSTRAINT, PROCEDURE, ENTITY)
}

/** One phone-local memory entry projected from the Room `memory` row. */
data class MemoryEntry(
    val key: String,
    val value: String,
    val updatedAt: Long,
    val kind: String,
    val importance: Int,
    val confidence: Double,
    val source: String,
    val sourceWorkerId: String,
    val tags: List<String>,
    val createdAt: Long,
    val lastUsedAt: Long,
    val useCount: Int,
)

/** In-memory projection of Room memory rows for the prompt/UI; no stored JSON shape. */
data class MemoryData(
    val global: List<MemoryEntry> = emptyList(),
    val projects: Map<String, List<MemoryEntry>> = emptyMap(),
)

/** Raw memory candidate passed through the single write gate. */
data class MemoryCandidate(
    val key: String,
    val value: String,
    val kind: String = MemoryKinds.FACT,
    val importance: Int = 3,
    val confidence: Double = 0.8,
    val source: String = MemoryStore.SOURCE_MANUAL,
    val sourceWorkerId: String = "",
    val tags: List<String> = emptyList(),
)

@Serializable
data class MemoryMerge(
    val into: String = "",
    val from: List<String> = emptyList(),
    val value: String = "",
)

@Serializable
data class MemoryImportanceUpdate(
    val key: String = "",
    val importance: Int = 0,
)

/** Strict JSON shape returned by the daily background consolidation LLM call. */
@Serializable
data class MemoryConsolidationPlan(
    val keep: List<String> = emptyList(),
    val merge: List<MemoryMerge> = emptyList(),
    val drop: List<String> = emptyList(),
    val update: List<MemoryImportanceUpdate> = emptyList(),
)

enum class MemoryPutStatus { ACCEPTED, REJECTED }

data class MemoryPutResult(
    val status: MemoryPutStatus,
    val entry: MemoryEntry? = null,
    val reason: String = "",
)

data class MemorySearchResult(
    val entries: List<ScopedMemory>,
    val tokens: Int,
)

/** One memory entry with its optional project scope (null = global). */
data class ScopedMemory(
    val projectId: String?,
    val entry: MemoryEntry,
)

internal fun MemoryEntity.toEntry(): MemoryEntry = MemoryEntry(
    key = key,
    value = value,
    updatedAt = updatedAt,
    kind = kind,
    importance = importance,
    confidence = confidence,
    source = source,
    sourceWorkerId = sourceWorkerId,
    tags = NodeJson.decodeFromString(ListSerializer(String.serializer()), tags),
    createdAt = createdAt,
    lastUsedAt = lastUsedAt,
    useCount = useCount,
)
