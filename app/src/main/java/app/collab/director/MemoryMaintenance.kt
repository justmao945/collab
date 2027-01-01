package app.collab.director

import app.collab.data.MemoryCandidate
import app.collab.data.MemoryPutStatus
import app.collab.data.MemoryStore
import app.collab.data.SettingsStore
import app.collab.net.DirectorGateway
import app.collab.schedule.ConsolidationResult
import app.collab.schedule.MaintenanceModelResolver
import app.collab.schedule.MemoryConsolidationAgent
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

/**
 * Background phone-local memory LLM maintenance: compaction-time extraction and scheduled or
 * manual consolidation. Extraction uses the scheduled-agent model route through
 * [MaintenanceModelResolver]; consolidation delegates to the shared [MemoryConsolidationAgent].
 * Both paths share one mutex so extraction and consolidation never run simultaneously.
 */
class MemoryMaintenance(
    private val settings: SettingsStore,
    private val memory: MemoryStore,
    private val gateway: DirectorGateway,
    private val clock: () -> Long = System::currentTimeMillis,
    consolidationAgent: MemoryConsolidationAgent? = null,
) {
    internal var log: (String) -> Unit = { message ->
        Logger.getLogger(LOGGER_NAME).warning(message)
    }
    private val extractionRunning = AtomicBoolean(false)
    private val strictJson = Json {
        ignoreUnknownKeys = false
        isLenient = false
        coerceInputValues = false
    }
    private val agent: MemoryConsolidationAgent by lazy {
        consolidationAgent ?: MemoryConsolidationAgent(settings, memory, gateway, clock)
    }

    internal suspend fun extractFrom(
        content: String,
        defaultProjectId: String? = null,
        workerId: String = "",
    ): MemoryExtractionResult? {
        val normalized = content.trim()
        if (normalized.isEmpty()) return null
        return agent.gate.withLock {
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
    internal fun extractInBackground(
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

    /** Delegates consolidation to the standalone agent; its gate serializes extraction too. */
    suspend fun consolidate(): ConsolidationResult = agent.consolidate()

    private suspend fun callModel(
        systemPrompt: String,
        userContent: String,
        failureContext: String,
    ): String? {
        val target = MaintenanceModelResolver.fromSettings(settings).resolve() ?: return null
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
                providerId = target.provider.id,
                modelId = target.model.modelId,
                apiKey = target.apiKey,
                sessionId = sessionId,
                messages = messages,
                tools = emptyList(),
                reasoningEffort = target.effort,
                onDelta = {},
            )
            completion.content?.takeIf { it.isNotBlank() }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            log(redactedFailure("$failureContext failed", e, target.apiKey))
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
    }
}
