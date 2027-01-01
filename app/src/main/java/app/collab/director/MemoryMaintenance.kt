package app.collab.director

import app.collab.data.MemoryCandidate
import app.collab.data.MemoryConsolidationPlan
import app.collab.data.MemoryEntry
import app.collab.data.MemoryPutStatus
import app.collab.data.MemoryStore
import app.collab.data.ScopedMemory
import app.collab.data.SettingsStore
import app.collab.net.DirectorGateway
import app.collab.provider.ModelCatalog
import java.util.concurrent.atomic.AtomicBoolean
import java.util.logging.Logger
import kotlin.math.max
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.KSerializer
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

internal const val MEMORY_EXTRACTION_MARKER = "MEMORY_EXTRACTION_V1"
internal const val MEMORY_CONSOLIDATION_MARKER = "MEMORY_CONSOLIDATION_V1"
internal const val MAX_EXTRACTION_ENTRIES = 8

@Serializable
internal data class ExtractedMemoryEntry(
    val key: String = "",
    val value: String = "",
    val kind: String = "",
    val importance: Int = 0,
    val confidence: Double = 0.0,
    val projectId: String? = null,
    val tags: List<String> = emptyList(),
)

@Serializable
internal data class ExtractedMemoryResponse(val entries: List<ExtractedMemoryEntry> = emptyList())

internal data class MemoryExtractionResult(val accepted: Int, val rejected: Int)

internal data class ConsolidationCounts(
    val kept: Int = 0,
    val merged: Int = 0,
    val dropped: Int = 0,
    val updated: Int = 0,
) {
    operator fun plus(other: ConsolidationCounts): ConsolidationCounts = ConsolidationCounts(
        kept = kept + other.kept,
        merged = merged + other.merged,
        dropped = dropped + other.dropped,
        updated = updated + other.updated,
    )
}

internal data class ConsolidationOutcome(
    val counts: ConsolidationCounts = ConsolidationCounts(),
    val error: String? = null,
) {
    val success: Boolean get() = error == null
}

/**
 * Background phone-local memory LLM maintenance: compaction-time extraction and scheduled or
 * manual consolidation. Both calls use the Director's selected provider/model (the phone Director
 * has no separate small tier, so it uses the default AgentSettings route).
 */
internal class MemoryMaintenance(
    private val settings: SettingsStore,
    private val memory: MemoryStore,
    private val gateway: DirectorGateway,
    private val clock: () -> Long = System::currentTimeMillis,
) {
    internal var log: (String) -> Unit = { message ->
        Logger.getLogger(LOGGER_NAME).warning(message)
    }
    private val mutex = Mutex()
    private val extractionRunning = AtomicBoolean(false)
    private val strictJson = Json {
        ignoreUnknownKeys = false
        isLenient = false
        coerceInputValues = false
    }

    suspend fun extractFrom(
        content: String,
        defaultProjectId: String? = null,
        workerId: String = "",
    ): MemoryExtractionResult? {
        val normalized = content.trim()
        if (normalized.isEmpty()) return null
        return mutex.withLock {
            val reply = callModel(EXTRACTION_PROMPT, normalized.take(MAX_EXTRACTION_CHARS), "memory extraction")
                ?: return@withLock null
            val parsed = decodeStrict(reply, ExtractedMemoryResponse.serializer())
            if (parsed == null) {
                log("memory extraction returned invalid JSON")
                return@withLock null
            }
            var accepted = 0
            var rejected = max(0, parsed.entries.size - MAX_EXTRACTION_ENTRIES)
            for (entry in parsed.entries.take(MAX_EXTRACTION_ENTRIES)) {
                val projectId = entry.projectId?.trim()?.takeIf { it.isNotEmpty() } ?: defaultProjectId
                val result = memory.put(
                    MemoryCandidate(
                        key = entry.key,
                        value = entry.value,
                        kind = entry.kind,
                        importance = entry.importance,
                        confidence = entry.confidence,
                        source = MemoryStore.SOURCE_AUTO,
                        sourceWorkerId = workerId,
                        tags = entry.tags,
                    ),
                    projectId,
                )
                if (result.status == MemoryPutStatus.ACCEPTED) accepted++ else rejected++
            }
            MemoryExtractionResult(accepted, rejected)
        }
    }

    /** Runs extraction once on [scope]; a compaction while one is running is skipped, no retry. */
    fun extractInBackground(
        scope: CoroutineScope,
        content: String,
        defaultProjectId: String? = null,
        workerId: String = "",
    ) {
        if (content.isBlank()) return
        if (!extractionRunning.compareAndSet(false, true)) return
        scope.launch {
            try {
                extractFrom(content, defaultProjectId, workerId)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                log(redactedFailure("memory extraction failed", e))
            } finally {
                extractionRunning.set(false)
            }
        }
    }

    /** Consolidates all memory entries in bounded 500-entry batches; plans apply atomically. */
    suspend fun consolidate(now: Long = clock()): ConsolidationOutcome = mutex.withLock {
        val entries = scopedEntries()
        if (entries.isEmpty()) return@withLock ConsolidationOutcome()
        val ordered = entries.sortedWith(
            compareByDescending<ScopedMemory> { it.entry.importance }
                .thenByDescending { maxOf(it.entry.updatedAt, it.entry.lastUsedAt) }
                .thenBy { it.entry.key }
                .thenBy { it.projectId.orEmpty() },
        )
        var counts = ConsolidationCounts()
        var index = 0
        val startedAt = clock()
        while (index < ordered.size) {
            if (index > 0 && clock() - startedAt >= MAX_CONSOLIDATION_MS) break
            val chunk = ordered.subList(index, minOf(index + MAX_CONSOLIDATION_BATCH, ordered.size))
            index += chunk.size
            val payload = buildJsonObject {
                put(
                    "entries",
                    buildJsonArray {
                        for (scoped in chunk) add(memoryEntryJson(scoped.entry, scoped.projectId))
                    },
                )
            }.toString()
            val reply = callModel(CONSOLIDATION_PROMPT, payload, "memory consolidation")
                ?: return@withLock ConsolidationOutcome(counts, "Consolidation model call failed.")
            val plan = decodeStrict(reply, MemoryConsolidationPlan.serializer())
            if (plan == null) {
                log("memory consolidation returned invalid JSON")
                return@withLock ConsolidationOutcome(counts, "Consolidation plan was invalid.")
            }
            if (!memory.applyConsolidation(plan, now)) {
                log("memory consolidation plan was rejected")
                return@withLock ConsolidationOutcome(counts, "Consolidation plan was rejected.")
            }
            counts += ConsolidationCounts(
                kept = plan.keep.size,
                merged = plan.merge.size,
                dropped = plan.drop.size,
                updated = plan.update.size,
            )
        }
        ConsolidationOutcome(counts)
    }

    private suspend fun scopedEntries(): List<ScopedMemory> {
        val data = memory.snapshot()
        val result = ArrayList<ScopedMemory>()
        for (entry in data.global) result += ScopedMemory(null, entry)
        for ((projectId, list) in data.projects) {
            for (entry in list) result += ScopedMemory(projectId, entry)
        }
        return result
    }

    private fun memoryEntryJson(
        entry: MemoryEntry,
        projectId: String?,
    ) = buildJsonObject {
        put("key", entry.key)
        put("value", entry.value)
        put("kind", entry.kind)
        put("importance", entry.importance)
        put("confidence", entry.confidence)
        if (projectId != null) put("projectId", projectId)
    }

    private suspend fun callModel(
        systemPrompt: String,
        userContent: String,
        failureContext: String,
    ): String? {
        val agent = settings.getAgentSettings()
        val providerId = ModelCatalog.resolve(agent.providerId, agent.modelId).providerId
        val apiKey = settings.readApiKey(providerId)?.takeIf { it.isNotBlank() } ?: return null
        val sessionId = settings.getOrCreateSessionId()
        val messages = buildJsonArray {
            add(
                buildJsonObject {
                    put("role", "system")
                    put("content", systemPrompt)
                },
            )
            add(
                buildJsonObject {
                    put("role", "user")
                    put("content", userContent)
                },
            )
        }
        return try {
            val completion = gateway.streamChat(
                providerId = providerId,
                modelId = agent.modelId,
                apiKey = apiKey,
                sessionId = sessionId,
                messages = messages,
                tools = emptyList(),
                reasoningEffort = agent.effort,
                onDelta = {},
            )
            completion.content?.takeIf { it.isNotBlank() }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            log(redactedFailure("$failureContext failed", e, apiKey))
            null
        }
    }

    private fun redactedFailure(summary: String, error: Throwable, secret: String? = null): String {
        var detail = error.message.orEmpty()
        if (!secret.isNullOrBlank()) detail = detail.replace(secret, REDACTED)
        for (pattern in SECRET_PATTERNS) detail = pattern.replace(detail, REDACTED)
        detail = detail.replace(WHITESPACE, " ").trim().take(MAX_LOG_DETAIL_CHARS)
        val type = error.javaClass.simpleName
        return if (detail.isEmpty()) "$summary ($type)" else "$summary ($type): $detail"
    }

    private fun <T> decodeStrict(reply: String, serializer: KSerializer<T>): T? {
        val start = reply.indexOf('{')
        val end = reply.lastIndexOf('}')
        if (start < 0 || end < start) return null
        return try {
            strictJson.decodeFromString(serializer, reply.substring(start, end + 1))
        } catch (_: Exception) {
            null
        }
    }

    companion object {
        const val MAX_EXTRACTION_CHARS = 12_000
        val EXTRACTION_PROMPT =
            "$MEMORY_EXTRACTION_MARKER\n" +
                "You extract durable phone-local memory for a coding assistant. Return ONLY one JSON " +
                "object with shape " +
                "{\"entries\":[{\"key\":\"short key\",\"value\":\"memory text\",\"kind\":\"fact|decision|preference|constraint|procedure|entity\",\"importance\":4,\"confidence\":0.9,\"projectId\":\"optional\",\"tags\":[\"optional\"]}]}. " +
                "Include only durable facts, decisions, preferences, constraints or procedures worth " +
                "remembering in future turns. Never include secrets, credentials, passwords, tokens, " +
                "transient status, guesses, or raw code/tool logs. Return {\"entries\":[]} when nothing " +
                "qualifies. At most 8 entries; each value at most 300 characters; automatic entries " +
                "must have importance 4 or 5."
        const val MAX_CONSOLIDATION_BATCH = 500
        const val MAX_CONSOLIDATION_MS = 30_000L
        private const val LOGGER_NAME = "app.collab.director.MemoryMaintenance"
        private const val REDACTED = "[redacted]"
        private const val MAX_LOG_DETAIL_CHARS = 200
        private val WHITESPACE = Regex("\\s+")
        private val SECRET_PATTERNS = listOf(
            Regex("(?i)\\b(?:bearer|basic)\\s+[A-Za-z0-9._~+/=-]{4,}"),
            Regex(
                "(?i)\\b(?:api[\\s_-]?key|apikey|token|secret|password|passwd|pwd|authorization)\\b" +
                    "\\s*[:=]\\s*\\S+",
            ),
            Regex("\\b(?:sk-[A-Za-z0-9_-]{8,}|sk-ant-[A-Za-z0-9_-]{8,}|ghp_[A-Za-z0-9]{8,}|xoxb-[A-Za-z0-9-]{8,})\\b"),
        )
        val CONSOLIDATION_PROMPT =
            "$MEMORY_CONSOLIDATION_MARKER\n" +
                "You consolidate phone-local memory entries. Return ONLY one JSON object with shape " +
                "{\"keep\":[\"key\"],\"merge\":[{\"into\":\"key\",\"from\":[\"key\"],\"value\":\"merged value\"}],\"drop\":[\"key\"],\"update\":[{\"key\":\"key\",\"importance\":4}]}. " +
                "keep lists keys to retain unchanged; merge combines the from keys into the into key " +
                "with the new value; drop lists keys to delete; update changes importance 1..5. Keys " +
                "must exactly match existing entries. Entries not listed in drop or merge are retained. " +
                "Never invent keys, secrets or facts. Return empty lists when no change is needed."
    }
}
