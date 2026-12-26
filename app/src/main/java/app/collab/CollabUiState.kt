package app.collab

import app.collab.db.DocumentEntity
import app.collab.db.DocumentSummary
import app.collab.db.TimelineMessageEntity
import app.collab.data.ChatStore
import app.collab.data.SyncCursor
import app.collab.db.TodoEntity
import app.collab.director.PendingTaskCancelRequest
import app.collab.model.AgentSettings
import app.collab.model.ChildProfile
import app.collab.model.ModelInfo
import app.collab.model.NodeDevice
import app.collab.model.NodeLogEntry
import app.collab.model.NodeModel
import app.collab.model.NodeProvider
import app.collab.model.NodeSettings
import app.collab.model.PairedNode
import app.collab.model.ProjectDetail
import app.collab.model.ProjectInfo
import app.collab.model.WorkerSnapshot
import app.collab.model.STATUS_RUNNING
import app.collab.net.SyncStatus

sealed interface AppRoute {
    data object Chat : AppRoute
    data object Tasks : AppRoute
    data class WorkerDetail(val workerId: String) : AppRoute
    data object Documents : AppRoute
    data class DocumentPreview(val documentId: String) : AppRoute
    data class DocumentEditor(val documentId: String?) : AppRoute
    data object Settings : AppRoute
    data object LargeModels : AppRoute
    data object Agent : AppRoute
    data object ChildAgents : AppRoute
    data class ChildProfileEdit(val profileId: String?) : AppRoute
    data object Node : AppRoute
    data object NodeProjects : AppRoute
    data class NodeProjectEdit(val projectId: String?) : AppRoute
    data object NodeModels : AppRoute
    data class NodeModelEdit(val alias: String?) : AppRoute
    data object NodeProviders : AppRoute
    data object NodeConfig : AppRoute
    data object NodeDevices : AppRoute
    data object NodeLogs : AppRoute
    data object PairScanner : AppRoute
}

object RouteCodec {
    fun encode(route: AppRoute): String = when (route) {
        AppRoute.Chat -> "chat"
        AppRoute.Tasks -> "tasks"
        is AppRoute.WorkerDetail -> "worker:${route.workerId}"
        AppRoute.Documents -> "documents"
        is AppRoute.DocumentPreview -> "docpreview:${route.documentId}"
        is AppRoute.DocumentEditor -> "docedit:${route.documentId.orEmpty()}"
        AppRoute.Settings -> "settings"
        AppRoute.LargeModels -> "settings:models"
        AppRoute.Agent -> "settings:agent"
        AppRoute.ChildAgents -> "settings:agents"
        is AppRoute.ChildProfileEdit -> "settings:agent-edit:${route.profileId.orEmpty()}"
        AppRoute.Node -> "settings:node"
        AppRoute.NodeProjects -> "settings:node-projects"
        is AppRoute.NodeProjectEdit -> "settings:node-project:${route.projectId.orEmpty()}"
        AppRoute.NodeModels -> "settings:node-models"
        is AppRoute.NodeModelEdit -> "settings:node-model:${route.alias.orEmpty()}"
        AppRoute.NodeProviders -> "settings:node-providers"
        AppRoute.NodeConfig -> "settings:node-config"
        AppRoute.NodeDevices -> "settings:node-devices"
        AppRoute.NodeLogs -> "settings:node-logs"
        AppRoute.PairScanner -> "pair"
    }

    fun decode(value: String?): AppRoute {
        val raw = value.orEmpty()
        return when {
            raw == "tasks" -> AppRoute.Tasks
            raw.startsWith("worker:") -> AppRoute.WorkerDetail(raw.removePrefix("worker:"))
            raw == "documents" -> AppRoute.Documents
            raw.startsWith("docpreview:") -> AppRoute.DocumentPreview(raw.removePrefix("docpreview:"))
            raw.startsWith("docedit:") -> AppRoute.DocumentEditor(
                raw.removePrefix("docedit:").takeIf { it.isNotEmpty() },
            )
            raw == "settings" -> AppRoute.Settings
            raw == "settings:models" -> AppRoute.LargeModels
            raw == "settings:agent" -> AppRoute.Agent
            raw == "settings:agents" -> AppRoute.ChildAgents
            raw.startsWith("settings:agent-edit:") -> AppRoute.ChildProfileEdit(
                raw.removePrefix("settings:agent-edit:").takeIf { it.isNotEmpty() },
            )
            raw == "settings:node" -> AppRoute.Node
            raw == "settings:node-projects" -> AppRoute.NodeProjects
            raw.startsWith("settings:node-project:") -> AppRoute.NodeProjectEdit(
                raw.removePrefix("settings:node-project:").takeIf { it.isNotEmpty() },
            )
            raw == "settings:node-models" -> AppRoute.NodeModels
            raw.startsWith("settings:node-model:") -> AppRoute.NodeModelEdit(
                raw.removePrefix("settings:node-model:").takeIf { it.isNotEmpty() },
            )
            raw == "settings:node-providers" -> AppRoute.NodeProviders
            raw == "settings:node-config" -> AppRoute.NodeConfig
            raw == "settings:node-devices" -> AppRoute.NodeDevices
            raw == "settings:node-logs" -> AppRoute.NodeLogs
            raw == "pair" -> AppRoute.PairScanner
            else -> AppRoute.Chat
        }
    }

    fun parent(route: AppRoute): AppRoute? = when (route) {
        AppRoute.Chat -> null
        AppRoute.Tasks -> AppRoute.Chat
        is AppRoute.WorkerDetail -> AppRoute.Tasks
        AppRoute.Documents -> AppRoute.Chat
        is AppRoute.DocumentPreview -> AppRoute.Documents
        is AppRoute.DocumentEditor -> if (route.documentId != null) {
            AppRoute.DocumentPreview(route.documentId)
        } else {
            AppRoute.Documents
        }
        AppRoute.Settings -> AppRoute.Chat
        AppRoute.LargeModels -> AppRoute.Settings
        AppRoute.Agent -> AppRoute.Settings
        AppRoute.ChildAgents -> AppRoute.Agent
        is AppRoute.ChildProfileEdit -> AppRoute.ChildAgents
        AppRoute.Node -> AppRoute.Settings
        AppRoute.NodeProjects -> AppRoute.Node
        is AppRoute.NodeProjectEdit -> AppRoute.NodeProjects
        AppRoute.NodeModels -> AppRoute.Node
        is AppRoute.NodeModelEdit -> AppRoute.NodeModels
        AppRoute.NodeProviders -> AppRoute.Node
        AppRoute.NodeConfig -> AppRoute.Node
        AppRoute.NodeDevices -> AppRoute.Node
        AppRoute.NodeLogs -> AppRoute.Node
        AppRoute.PairScanner -> AppRoute.Node
    }
}

data class TimelineItem(
    val id: String,
    val role: String,
    val kind: String,
    val content: String,
    val createdAt: Long,
    val status: String,
    val refId: String? = null,
    val title: String? = null,
    val streaming: Boolean = false,
)

enum class ComposerAction { FUNCTIONS, SEND, STOP }

enum class FunctionItem { TASKS, DOCUMENTS, SETTINGS }

object UiLogic {
    /** The composer action follows the Director's activity, not only its in-flight model call. */
    fun composerAction(draft: String, directorActive: Boolean): ComposerAction = when {
        directorActive -> ComposerAction.STOP
        draft.isNotBlank() -> ComposerAction.SEND
        else -> ComposerAction.FUNCTIONS
    }

    /** Exactly three craft grid items: Tasks, Documents, Settings. No fourth feature. */
    val functionItems: List<FunctionItem> = listOf(
        FunctionItem.TASKS,
        FunctionItem.DOCUMENTS,
        FunctionItem.SETTINGS,
    )

    fun runningBadgeCount(workers: List<WorkerSnapshot>): Int =
        workers.count { it.status == STATUS_RUNNING }

    /**
     * Workers arrive in the Agent Node's immutable creation/list order (persisted by cache ordinal).
     * Never re-sort by millisecond timestamps or ids: same-millisecond workers must keep their
     * authoritative order through snapshots, events, Room and UI.
     */
    fun orderWorkers(workers: List<WorkerSnapshot>): List<WorkerSnapshot> = workers

    fun visibleProfiles(profiles: List<ChildProfile>): List<ChildProfile> =
        profiles.filterNot { it.archived }
            .sortedWith(compareBy<ChildProfile> { it.name.lowercase() }.thenBy { it.id })

    fun profileEffortOptions(model: ModelInfo?, currentEffort: String): List<String> {
        val base = linkedSetOf("")
        model?.efforts?.forEach { effort ->
            if (effort.isNotBlank()) base += effort
        }
        if (currentEffort.isNotBlank()) base += currentEffort
        return base.toList()
    }

    fun modelEffortText(
        modelAlias: String,
        modelName: String?,
        effort: String?,
        models: List<ModelInfo>,
        defaultEffortLabel: String = "default",
    ): String {
        val catalog = models.firstOrNull { it.alias == modelAlias }
        val displayName = modelName?.takeIf { it.isNotBlank() }
            ?: catalog?.name?.takeIf { it.isNotBlank() }
            ?: modelAlias.ifBlank { "—" }
        val effectiveEffort = effort?.takeIf { it.isNotBlank() }
            ?: catalog?.defaultEffort?.takeIf { it.isNotBlank() }
            ?: defaultEffortLabel
        return "$displayName · $effectiveEffort"
    }

    /**
     * Persisted timeline rows plus at most one incremental `__streaming__` row for nonblank
     * streamed text. Model reasoning is never mapped into the visible timeline.
     *
     * The streaming row is suppressed only by the final assistant row for the *same* text
     * (same content, status complete), so a persisted stopped/error row can never hide live
     * streaming of the retried or continued answer.
     */
    fun mergeTimeline(
        messages: List<TimelineMessageEntity>,
        streamingText: String,
    ): List<TimelineItem> {
        val items = messages.map { message ->
            TimelineItem(
                id = message.id,
                role = message.role,
                kind = message.kind,
                content = message.content,
                createdAt = message.createdAt,
                status = message.status,
                refId = message.refId,
                title = message.title,
            )
        }.toMutableList()
        if (streamingText.isNotBlank()) {
            val last = items.lastOrNull()
            val persistedFinal = last != null &&
                last.role == ChatStore.ROLE_ASSISTANT &&
                last.status == ChatStore.STATUS_COMPLETE &&
                last.content == streamingText
            if (!persistedFinal) {
                items += TimelineItem(
                    id = STREAMING_ITEM_ID,
                    role = ChatStore.ROLE_ASSISTANT,
                    kind = ChatStore.KIND_CHAT,
                    content = streamingText,
                    createdAt = Long.MAX_VALUE,
                    status = ChatStore.STATUS_STREAMING,
                    streaming = true,
                )
            }
        }
        return items
    }

    /** Id of the single transient streaming row; persisted rows never use this id. */
    const val STREAMING_ITEM_ID = "__streaming__"
}

data class CollabUiState(
    val loading: Boolean = true,
    val databaseFailure: String? = null,
    val route: AppRoute = AppRoute.Chat,
    val draft: String = "",
    val timeline: List<TimelineItem> = emptyList(),
    /** Actual Director activity: a running round, a pending trigger, or a queued handoff. */
    val directorActive: Boolean = false,
    val streamingText: String = "",
    val todo: List<TodoEntity> = emptyList(),
    val documents: List<DocumentEntity> = emptyList(),
    val documentsLoaded: Boolean = false,
    val workers: List<WorkerSnapshot> = emptyList(),
    val profiles: List<ChildProfile> = emptyList(),
    val models: List<ModelInfo> = emptyList(),
    val projects: List<ProjectInfo> = emptyList(),
    val pairedNode: PairedNode? = null,
    val nodeSettings: NodeSettings? = null,
    val nodeSettingsLoading: Boolean = false,
    val nodeProjects: List<ProjectDetail> = emptyList(),
    val nodeProjectsLoading: Boolean = false,
    val nodeModels: List<NodeModel> = emptyList(),
    val nodeModelsLoading: Boolean = false,
    val nodeProviders: List<NodeProvider> = emptyList(),
    val nodeProvidersLoading: Boolean = false,
    val nodeDevices: List<NodeDevice> = emptyList(),
    val nodeDevicesLoading: Boolean = false,
    val nodeLogs: List<NodeLogEntry> = emptyList(),
    val nodeLogsLoading: Boolean = false,
    val syncStatus: SyncStatus = SyncStatus(),
    val syncCursor: SyncCursor = SyncCursor(),
    val agentSettings: AgentSettings = AgentSettings(),
    val kimiKeyPresent: Boolean = false,
    val kimiKeyLoaded: String? = null,
    val kimiKeyLoadedReady: Boolean = false,
    val kimiTestRunning: Boolean = false,
    val kimiTestStatus: UiText? = null,
    val pairing: Boolean = false,
    val pairingOrigin: String? = null,
    val pairingError: UiText? = null,
    val pairingResetRequired: Boolean = false,
    val pendingTaskCancel: PendingTaskCancelRequest? = null,
    val message: UiText? = null,
) {
    val documentSummaries: List<DocumentSummary>
        get() = documents.map { DocumentSummary(it.id, it.title, it.version, it.createdAt, it.updatedAt) }

    fun worker(workerId: String): WorkerSnapshot? = workers.firstOrNull { it.id == workerId }
}
