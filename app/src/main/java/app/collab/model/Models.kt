package app.collab.model

import kotlinx.serialization.Serializable

/** Shared server contract DTOs. All decoding is lenient via Json { ignoreUnknownKeys = true }. */

@Serializable
data class ProjectInfo(
    val id: String = "",
    val name: String = "",
    val allowWrite: Boolean = false,
)

@Serializable
data class ModelInfo(
    val alias: String = "",
    val name: String = "",
    val provider: String = "",
    val modelId: String = "",
    val efforts: List<String> = emptyList(),
    val defaultEffort: String? = null,
)

@Serializable
data class ChildProfile(
    val id: String = "",
    val slug: String = "",
    val name: String = "",
    val intendedUse: String = "",
    val prompt: String = "",
    val modelAlias: String = "",
    val effort: String = "",
    val toolPolicy: String = TOOL_POLICY_READ_ONLY,
    val defaultProjectId: String? = null,
    val revision: Int = 0,
    val archived: Boolean = false,
)

@Serializable
data class WorkerSnapshot(
    val id: String = "",
    val projectId: String = "",
    val profileId: String = "",
    val profileRevision: Int = 0,
    val name: String = "",
    val modelAlias: String = "",
    val modelName: String = "",
    val effort: String = "",
    val toolPolicy: String = "",
    val brief: String = "",
    val status: String = STATUS_QUEUED,
    val currentActivity: String = "",
    val turn: Int = 0,
    @Serializable(with = Rfc3339TimestampSerializer::class)
    val createdAt: Long = 0,
    @Serializable(with = Rfc3339TimestampSerializer::class)
    val updatedAt: Long = 0,
    val result: String? = null,
    val error: String? = null,
    val changedPaths: List<String> = emptyList(),
    val testEvidence: List<String> = emptyList(),
)

@Serializable
data class WorkerSteerRequest(
    val requestId: String,
    val message: String,
)

@Serializable
data class WorkerAbortRequest(
    val requestId: String,
)

@Serializable
data class WorkerCreateRequest(
    val requestId: String,
    val projectId: String,
    val profileId: String,
    val modelAlias: String? = null,
    val effort: String? = null,
    val brief: String,
)

@Serializable
data class ProfileWriteRequest(
    val id: String? = null,
    val slug: String? = null,
    val name: String,
    val intendedUse: String,
    val prompt: String,
    val modelAlias: String,
    val effort: String,
    val toolPolicy: String,
    val defaultProjectId: String? = null,
    val revision: Int? = null,
)

@Serializable
data class PairRequest(
    val code: String,
    val deviceName: String,
)

@Serializable
data class PairResponse(
    val deviceId: String = "",
    val deviceToken: String = "",
    val serverName: String = "",
)

@Serializable
data class ServerEvent(
    val epoch: String = "",
    val seq: Long = 0,
    val type: String = "",
    val workerId: String? = null,
    @Serializable(with = Rfc3339TimestampSerializer::class)
    val occurredAt: Long = 0,
    val data: kotlinx.serialization.json.JsonObject? = null,
)

@Serializable
data class AgentSettings(
    val prompt: String = DEFAULT_AGENT_PROMPT,
    val effort: String = DEFAULT_EFFORT,
    val contextThresholdPercent: Int = DEFAULT_THRESHOLD_PERCENT,
) {
    val thresholdTokens: Long
        get() = CONTEXT_WINDOW_TOKENS * contextThresholdPercent.coerceIn(MIN_THRESHOLD_PERCENT, MAX_THRESHOLD_PERCENT) / 100
}

data class PairedServer(
    val origin: String,
    val spki: String,
    val serverName: String,
    val deviceId: String,
    val token: String,
    val pairedAt: Long,
)

enum class DocumentSaveResult {
    SAVED,
    CONFLICT,
}

const val KIMI_MODEL = "k3.1-pro"
const val KIMI_CHAT_ENDPOINT = "https://api.kimi.com/coding/v1/chat/completions"
const val KIMI_SEARCH_ENDPOINT = "https://api.kimi.com/coding/v1/search"
const val KIMI_FETCH_ENDPOINT = "https://api.kimi.com/coding/v1/fetch"

const val CONTEXT_WINDOW_TOKENS = 1_048_576L
const val DEFAULT_THRESHOLD_PERCENT = 50
const val MIN_THRESHOLD_PERCENT = 10
const val MAX_THRESHOLD_PERCENT = 95
const val DEFAULT_EFFORT = "high"
val THINKING_EFFORTS = listOf("low", "high", "max")

const val TOOL_POLICY_READ_ONLY = "read_only"
const val TOOL_POLICY_READ_WRITE = "read_write"
val TOOL_POLICIES = listOf(TOOL_POLICY_READ_ONLY, TOOL_POLICY_READ_WRITE)

const val STATUS_QUEUED = "queued"
const val STATUS_RUNNING = "running"
const val STATUS_IDLE = "idle"
const val STATUS_FAILED = "failed"
const val STATUS_INTERRUPTED = "interrupted"
const val STATUS_CANCELLED = "cancelled"
const val STATUS_DEAD = "dead"

val WORKER_STATUSES = listOf(
    STATUS_QUEUED,
    STATUS_RUNNING,
    STATUS_IDLE,
    STATUS_FAILED,
    STATUS_INTERRUPTED,
    STATUS_CANCELLED,
    STATUS_DEAD,
)

val TERMINAL_WORKER_STATUSES = setOf(
    STATUS_IDLE,
    STATUS_FAILED,
    STATUS_INTERRUPTED,
    STATUS_CANCELLED,
    STATUS_DEAD,
)

val ACTIVE_WORKER_STATUSES = setOf(STATUS_QUEUED, STATUS_RUNNING)

const val DEFAULT_AGENT_PROMPT =
    "You are the single Super Agent (Director) for this collab workspace. " +
        "You have a persistent global to-do list, native document tools, web search/fetch through Kimi, " +
        "project inspection and child-agent worker tools. Do not claim capabilities you do not have: there is " +
        "no shell, no arbitrary file system access and no device control. Use delegate_task for substantial " +
        "implementation work, give precise briefs, wait for completion events, and report results concisely. " +
        "Keep the user's visible timeline readable and use Markdown."
