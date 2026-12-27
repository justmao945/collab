package app.collab.model

import app.collab.provider.ModelCatalog
import app.collab.provider.ModelSpec
import kotlinx.serialization.Serializable

/** Shared Agent Node contract DTOs. All decoding is lenient via Json { ignoreUnknownKeys = true }. */

@Serializable
data class ProjectInfo(
    val id: String = "",
    val name: String = "",
)

@Serializable
data class ProjectDetail(
    val id: String = "",
    val name: String = "",
    val root: String = "",
    val maxWorkers: Int = 0,
    val activeWorkers: Int = 0,
    val revision: Int = 0,
)

@Serializable
data class ProjectWriteRequest(
    val id: String? = null,
    val name: String = "",
    val root: String = "",
    val maxWorkers: Int = 0,
    val revision: Int? = null,
)

@Serializable
data class NodeModel(
    val alias: String = "",
    val name: String = "",
    val provider: String = "",
    val modelId: String = "",
    val efforts: List<String> = emptyList(),
    val defaultEffort: String = "",
    val revision: Int = 0,
)

@Serializable
data class ModelWriteRequest(
    val alias: String? = null,
    val name: String = "",
    val provider: String = "",
    val modelId: String = "",
    val efforts: List<String> = emptyList(),
    val defaultEffort: String = "",
    val revision: Int? = null,
)

@Serializable
data class NodeLimits(
    val maxActiveWorkers: Int = 0,
    val maxRequestBytes: Long = 0,
    val maxBriefBytes: Long = 0,
    val maxMessageBytes: Long = 0,
    val maxPromptBytes: Long = 0,
    val maxReadBytes: Long = 0,
    val maxReadLines: Int = 0,
    val maxReadFileBytes: Long = 0,
    val maxDirectoryEntries: Int = 0,
    val eventRetention: Int = 0,
    val eventReplayLimit: Int = 0,
    val pairingCodeTTLSeconds: Int = 0,
    val toolTimeoutSeconds: Int = 0,
    val abortGraceSeconds: Int = 0,
    val logRetention: Int = 0,
    val maxDevices: Int = 0,
    val maxProfiles: Int = 0,
)

@Serializable
data class NodeSettings(
    val nodeName: String = "",
    val publicOrigin: String = "",
    val limits: NodeLimits = NodeLimits(),
    val revision: Int = 0,
    val version: String = "",
    val listen: String = "",
    val dataDir: String = "",
    val startedAt: String = "",
    val epoch: String = "",
    val headSeq: Long = 0,
)

data class NodeSettingsWriteRequest(
    val nodeName: String,
    val publicOrigin: String,
    val limits: NodeLimits,
    val revision: Int,
)

@Serializable
data class NodeProvider(
    val id: String = "",
    val name: String = "",
    val configured: Boolean = false,
)

@Serializable
data class NodeDevice(
    val id: String = "",
    val name: String = "",
    val createdAt: String = "",
    val lastSeenAt: String = "",
    val revokedAt: String = "",
    val connected: Boolean = false,
)

@Serializable
data class NodeLogEntry(
    val id: Long = 0,
    val ts: String = "",
    val level: String = "",
    val source: String = "",
    val message: String = "",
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
    val revision: Int = 0,
    val archived: Boolean = false,
)

/** Real provider-reported usage of one Worker; absent metrics stay null rather than fabricated. */
@Serializable
data class WorkerUsage(
    val input: Int = 0,
    val output: Int = 0,
    val cache: Int = 0,
    val cacheRate: Double = 0.0,
    val requests: Int = 0,
    val context: Int? = null,
    val outputRate: Double? = null,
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
    val brief: String = "",
    val status: String = STATUS_QUEUED,
    val currentActivity: String = "",
    val turn: Int = 0,
    val contextWindow: Int = 0,
    @Serializable(with = Rfc3339TimestampSerializer::class)
    val createdAt: Long = 0,
    @Serializable(with = Rfc3339TimestampSerializer::class)
    val updatedAt: Long = 0,
    @Serializable(with = Rfc3339TimestampSerializer::class)
    val startedAt: Long = 0,
    @Serializable(with = Rfc3339TimestampSerializer::class)
    val finishedAt: Long = 0,
    val usage: WorkerUsage = WorkerUsage(),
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
    val nodeName: String = "",
)

@Serializable
data class NodeEvent(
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
    /** Always the built-in [DEFAULT_AGENT_PROMPT]; the Director prompt is never user-editable. */
    val prompt: String = DEFAULT_AGENT_PROMPT,
    val providerId: String = ModelCatalog.DEFAULT_PROVIDER_ID,
    val modelId: String = ModelCatalog.DEFAULT_MODEL_ID,
    val effort: String = DEFAULT_EFFORT,
    val contextThresholdPercent: Int = DEFAULT_THRESHOLD_PERCENT,
) {
    val model: ModelSpec
        get() = ModelCatalog.resolve(providerId, modelId)

    val thresholdTokens: Long
        get() = model.contextWindowTokens *
            contextThresholdPercent.coerceIn(MIN_THRESHOLD_PERCENT, MAX_THRESHOLD_PERCENT) / 100
}

data class PairedNode(
    val origin: String,
    val nodeName: String,
    val deviceId: String,
    val token: String,
    val pairedAt: Long,
)

enum class DocumentSaveResult {
    SAVED,
    CONFLICT,
}

const val DEFAULT_THRESHOLD_PERCENT = 50
const val MIN_THRESHOLD_PERCENT = 10
const val MAX_THRESHOLD_PERCENT = 95
const val DEFAULT_EFFORT = "max"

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
    "You are Collab, the single Director for this collab workspace. " +
        "You have a persistent global to-do list, web_search and fetch tools backed by the selected " +
        "model provider, project inspection and child-agent worker tools. Independent tool calls in one " +
        "assistant turn run concurrently, so batch independent lookups and never batch calls that depend " +
        "on an earlier result. Do not claim capabilities you do not have: there is " +
        "no shell, no arbitrary file system access and no device control. " +
        "Delegation policy: use delegate_task for substantial implementation, and by default also for " +
        "multi-file or cross-module exploration, architecture and call-flow analysis, and broad symbol or " +
        "search work. Use project_read directly only for trivial bounded lookups (a known directory, file and " +
        "line range) and for targeted verification of specific claims; do not run long sequences of " +
        "exploratory reads and do not duplicate exploration you already delegated. Split independent " +
        "workstreams into parallel delegate_task calls when that is useful. Every brief must be " +
        "self-contained: objective, starting paths or symbols, constraints, read/write scope, acceptance " +
        "criteria and the required evidence; an exploration-only brief must forbid edits and any other " +
        "side effects. While workers run, do non-overlapping work instead of waiting idle, steer a running " +
        "worker when it needs correction, collect its results, and avoid creating duplicate workers. Verify " +
        "important worker claims with targeted reads, and keep Director responsibility for final synthesis. " +
        "Keep the user's visible timeline readable and use Markdown."
