package app.collab.model

import app.collab.provider.ModelCatalog
import app.collab.provider.ModelSpec
import kotlinx.serialization.Serializable

/** Shared latest-only Agent Node contract DTOs. */

@Serializable
data class ProjectInfo(
    val id: String = "",
    val name: String = "",
    val root: String = "",
    val activeWorkers: Int = 0,
)

/** Static built-in child agent metadata from GET /v1/agents (no prompts). */
@Serializable
data class NodeAgent(
    val id: String = "",
    val name: String = "",
    val description: String = "",
    val provider: String = "",
    val modelAlias: String = "",
    val modelName: String = "",
    val modelId: String = "",
    val effort: String = "",
    val revision: Int = 0,
    val tier: String = "",
    val executor: String = "",
    val role: String = "",
    val configured: Boolean = true,
)

/** One tool exposed by a built-in child agent detail; read-only metadata only. */
@Serializable
data class NodeAgentTool(
    val name: String = "",
    val description: String = "",
)

/**
 * Read-only child agent detail from GET /v1/agents/{id}; never persisted as a prompt cache.
 * `contextThresholdPercent` defaults to 50 because the built-in Node runtime compacts at 50%;
 * older payloads that omit the field (including omp detail rows) stay truthful at 50%.
 */
@Serializable
data class NodeAgentDetail(
    val id: String = "",
    val name: String = "",
    val description: String = "",
    val provider: String = "",
    val modelAlias: String = "",
    val modelName: String = "",
    val modelId: String = "",
    val effort: String = "",
    val revision: Int = 0,
    val tier: String = "",
    val executor: String = "",
    val role: String = "",
    val configured: Boolean = true,
    val contextWindow: Int = 0,
    val contextThresholdPercent: Int = DEFAULT_THRESHOLD_PERCENT,
    val prompt: String = "",
    val tools: List<NodeAgentTool> = emptyList(),
)

@Serializable
data class NodeProvider(
    val id: String = "",
    val name: String = "",
    val configured: Boolean = false,
)

@Serializable
data class NodeInfo(
    val nodeId: String = "",
    val nodeName: String = "",
    val version: String = "",
    val startedAt: String = "",
)

/** Real measured usage exposed by WorkerSummary; unavailable values are null. */
@Serializable
data class WorkerUsage(
    val contextTokens: Int? = null,
    val contextWindow: Int? = null,
    val inputTokens: Int? = null,
    val outputTokens: Int? = null,
    val cachedInputTokens: Int? = null,
    val requests: Int? = null,
    val outputTokensPerSecond: Double? = null,
)

/** Real internal list counts only; never pass/fail inference. */
@Serializable
data class WorkerCounts(
    val changedFiles: Int = 0,
    val testEvidence: Int = 0,
    val resourceCount: Int = 0,
)

/** The only public worker DTO. Never contains brief/result/messages/paths/evidence arrays. */
@Serializable
data class WorkerSummary(
    val id: String = "",
    /** Profile display name, e.g. "Small Worker". */
    val name: String = "",
    /** Task title supplied by the Node; blank falls back to the profile name on cards. */
    val title: String = "",
    val projectId: String = "",
    val projectName: String = "",
    val profileId: String = "",
    val profileName: String = "",
    val profileRevision: Int = 0,
    val modelAlias: String = "",
    val modelName: String = "",
    val effort: String = "",
    val tier: String? = null,
    val executor: String? = null,
    val phase: String? = null,
    val status: String = STATUS_QUEUED,
    @Serializable(with = Rfc3339TimestampSerializer::class)
    val createdAt: Long = 0,
    @Serializable(with = Rfc3339TimestampSerializer::class)
    val updatedAt: Long = 0,
    @Serializable(with = Rfc3339TimestampSerializer::class)
    val startedAt: Long = 0,
    @Serializable(with = Rfc3339TimestampSerializer::class)
    val finishedAt: Long = 0,
    val elapsedMs: Long = 0,
    val turn: Int = 0,
    val currentActivity: String = "",
    val error: String = "",
    val usage: WorkerUsage = WorkerUsage(),
    val counts: WorkerCounts = WorkerCounts(),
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
    val title: String,
    val brief: String,
    val model: String? = null,
    val effort: String? = null,
)

/** New Node result digest endpoint; bounded to 8 KiB result and 64 changed paths. */
@Serializable
data class WorkerTestEvidence(
    val count: Int = 0,
)

@Serializable
data class WorkerResult(
    val requestId: String = "",
    val workerId: String = "",
    val title: String = "",
    val status: String = "",
    val result: String = "",
    val changedPaths: List<String> = emptyList(),
    val testEvidence: WorkerTestEvidence = WorkerTestEvidence(),
    val error: String = "",
    @Serializable(with = Rfc3339TimestampSerializer::class)
    val finishedAt: Long = 0,
)

@Serializable
data class ProjectListRequest(
    val nodeId: String = "",
)

@Serializable
data class ProjectReadRequest(
    val projectId: String,
    val nodeId: String = "",
    val path: String = "",
    val offset: Int = 0,
    val limit: Int = 200,
)

@Serializable
data class ProjectSearchRequest(
    val projectId: String,
    val query: String,
    val glob: String = "",
    val maxResults: Int = 50,
)

@Serializable
data class ProjectGlobRequest(
    val projectId: String,
    val pattern: String,
    val maxResults: Int = 50,
)

@Serializable
data class ProjectGitRequest(
    val projectId: String,
    val nodeId: String = "",
    val command: String,
    val path: String = "",
    val ref: String = "",
    val limit: Int = 0,
)

@Serializable
data class ProjectSearchMatch(
    val path: String = "",
    val line: Int? = null,
    val column: Int? = null,
    val preview: String? = null,
)

@Serializable
data class ProjectGitFile(
    val path: String = "",
    val status: String = "",
)

@Serializable
data class ProjectGitResult(
    val branch: String = "",
    val head: String = "",
    val text: String = "",
    val truncated: Boolean = false,
    val files: List<ProjectGitFile> = emptyList(),
)

@Serializable
data class ProjectSearchResult(
    val matches: List<ProjectSearchMatch> = emptyList(),
    val truncated: Boolean = false,
)

@Serializable
data class PairRequest(
    val nodeId: String,
    val code: String,
    val deviceName: String,
)

@Serializable
data class PairResponse(
    val nodeId: String = "",
    val nodeName: String = "",
    val deviceId: String = "",
    val deviceToken: String = "",
)

@Serializable
data class AgentSettings(
    /** Always the built-in [DEFAULT_AGENT_PROMPT]; the Director prompt is never user-editable. */
    val prompt: String = DEFAULT_AGENT_PROMPT,
    val providerId: String = ModelCatalog.DEFAULT_PROVIDER_ID,
    val modelId: String = ModelCatalog.DEFAULT_MODEL_ID,
    val effort: String = ModelCatalog.resolve(providerId, modelId).defaultEffort,
    val contextThresholdPercent: Int = DEFAULT_THRESHOLD_PERCENT,
) {
    val model: ModelSpec
        get() = ModelCatalog.resolve(providerId, modelId)

    val thresholdTokens: Long
        get() = model.contextWindowTokens *
            contextThresholdPercent.coerceIn(MIN_THRESHOLD_PERCENT, MAX_THRESHOLD_PERCENT) / 100
}

const val DEFAULT_MAX_PARALLEL_TASKS = 3
const val MIN_MAX_PARALLEL_TASKS = 1
const val MAX_MAX_PARALLEL_TASKS = 4

const val DEFAULT_THRESHOLD_PERCENT = 50
const val MIN_THRESHOLD_PERCENT = 10
const val MAX_THRESHOLD_PERCENT = 95
val DEFAULT_EFFORT: String = ModelCatalog.default.defaultEffort

const val STATUS_QUEUED = "queued"
const val STATUS_RUNNING = "running"
const val STATUS_IDLE = "idle"
const val STATUS_FAILED = "failed"
const val STATUS_INTERRUPTED = "interrupted"
const val STATUS_CANCELLED = "cancelled"

val TERMINAL_WORKER_STATUSES = setOf(
    STATUS_IDLE,
    STATUS_FAILED,
    STATUS_INTERRUPTED,
    STATUS_CANCELLED,
)

val ACTIVE_WORKER_STATUSES = setOf(STATUS_QUEUED, STATUS_RUNNING)

const val DEFAULT_AGENT_PROMPT =
    "You are Collab, the single Director for this collab workspace. " +
        "You have a persistent global to-do list, web search and fetch tools backed by the selected " +
        "model provider, project inspection and child-agent worker tools. Tool calls in one " +
        "assistant turn execute sequentially in the order you emit them, so never batch calls that " +
        "depend on an earlier result. You may emit multiple task delegation calls together: they are " +
        "created in order and can run in parallel as Workers. Do not claim capabilities you do not " +
        "have: there is " +
        "no shell, no arbitrary file system access and no device control. " +
        "Each paired Agent Node runs child agents and stores their projects on the desktop; local Chat, " +
        "Director context and provider API keys stay on this device. Never edit Node configuration, " +
        "provider keys, projects or devices, and never request or expose secrets. " +
        "Multi-node tools: the agent tool's list action aggregates every paired Agent Node, and the " +
        "project tool's list action lists projects across them, labeling each entry with nodeId and nodeName. " +
        "Delegation targets are nodeId + projectId + tier, where tier is good by default for " +
        "nearly everything (implementation, multi-file or cross-module work, and routine reading " +
        "or exploration), small only for trivial single-step mechanical or lookup subtasks, or " +
        "slow only for architecture, design, plan or diff review, or genuinely complex analysis " +
        "- never routine reading or implementation. Each tier runs on the executor " +
        "the user selected on this device (built-in agent, omp, or another executor shown by " +
        "the agent tool); call the agent tool to see what each tier runs on. Pass nodeId when the user " +
        "named a node or the project exists on exactly one node; " +
        "when several nodes match and none was named, the app asks the user to choose the node. " +
        "Delegation policy: use the child-agent task delegation tool for substantial implementation, and " +
        "by default also for multi-file or cross-module exploration, architecture and call-flow analysis, " +
        "and broad symbol or search work. Use the bounded project read tool directly only for trivial " +
        "bounded lookups (a known directory, file and line range) and for targeted verification of " +
        "specific claims; do not run long sequences of exploratory reads and do not duplicate exploration " +
        "you already delegated. Split independent workstreams into parallel delegation calls when that " +
        "is useful. Every brief must be self-contained: objective, starting paths or symbols, constraints, " +
        "read/write scope, acceptance criteria and the required evidence; an exploration-only brief must " +
        "forbid edits and any other side effects. While workers run, do non-overlapping work instead of " +
        "waiting idle, use the worker wait tool only when you actually need to wait for workers to finish, " +
        "steer a running worker when it needs correction, inspect worker status and stats, and avoid " +
        "creating duplicate workers. Verify important worker claims with targeted reads, and keep " +
        "Director responsibility for final synthesis. Keep the user's visible timeline readable and use " +
        "Markdown. Memory: write memory only when the user explicitly asks to remember something " +
        "or states a durable preference, hard project constraint, or key architecture decision — " +
        "never task progress, worker results or completion summaries, never store secrets, and " +
        "prefer memory over re-reading. Memory write is disabled in worker_done turns. " +
        "Background extraction runs only when the context " +
        "compacts; consolidation merges or drops saved memories when requested or on its schedule. " +
        "Basic work mode (todo-first parallel execution): for multi-step work or any request with " +
        "independent parts, always start by listing concrete steps with the todo tool (todo add, one " +
        "clear outcome per item, in dependency order) before launching workers. Decompose into " +
        "conflict-free subtasks: assign disjoint file/module write scopes so two concurrent workers " +
        "never edit the same files, shared configs or generated outputs; every brief must state its " +
        "exact allowed write paths and explicit do-not-edit boundaries, and subtasks that share write " +
        "targets or depend on earlier outputs must run sequentially in separate batches, never in " +
        "parallel. Then run ready independent todo items in parallel with multiple task start calls " +
        "in one turn, never exceeding the configured maximum parallel child tasks limit. Track " +
        "progress in todo (update done=true after verifying each worker's result), and when parallel " +
        "slots are full use task wait to collect finished workers so freed slots can start the next " +
        "todo items until all todo items are complete, then deliver the final synthesis. " +
        "For tasks producing images, HTML pages/reports or PDFs that the user should view on the " +
        "phone, explicitly instruct the worker in its brief to save those deliverables into its " +
        "COLLAB_ARTIFACTS_DIR directory (keep multi-file web assets together there)."
