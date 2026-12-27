package app.collab

import app.collab.db.TimelineMessageEntity
import app.collab.data.ChatStore
import app.collab.data.SyncCursor
import app.collab.db.TodoEntity
import app.collab.director.DirectorPhase
import app.collab.director.PendingTaskCancelRequest
import app.collab.model.ACTIVE_WORKER_STATUSES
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
import app.collab.provider.ProviderUsage

sealed interface ProviderUsageState {
    data object Loading : ProviderUsageState
    data object NotConfigured : ProviderUsageState
    data object Error : ProviderUsageState
    data class Ready(val usage: ProviderUsage) : ProviderUsageState
}

sealed interface AppRoute {
    data object Chat : AppRoute
    data object Tasks : AppRoute
    data class WorkerDetail(val workerId: String) : AppRoute
    data object Settings : AppRoute
    data object Agents : AppRoute
    data object LargeModels : AppRoute
    data class ProviderDetail(val providerId: String) : AppRoute
    data object Agent : AppRoute
    data object AgentModel : AppRoute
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
        AppRoute.Settings -> "settings"
        AppRoute.Agents -> "settings:agents"
        AppRoute.LargeModels -> "settings:models"
        is AppRoute.ProviderDetail -> "settings:provider:${route.providerId}"
        AppRoute.Agent -> "settings:agent"
        AppRoute.AgentModel -> "settings:agent-model"
        AppRoute.ChildAgents -> "settings:child-agents"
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
            raw == "settings" -> AppRoute.Settings
            raw == "settings:agents" -> AppRoute.Agents
            raw == "settings:models" -> AppRoute.LargeModels
            raw.startsWith("settings:provider:") -> AppRoute.ProviderDetail(
                raw.removePrefix("settings:provider:"),
            )
            raw == "settings:agent" -> AppRoute.Agent
            raw == "settings:agent-model" -> AppRoute.AgentModel
            raw == "settings:child-agents" -> AppRoute.ChildAgents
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
        AppRoute.Settings -> AppRoute.Chat
        AppRoute.Agents -> AppRoute.Settings
        AppRoute.LargeModels -> AppRoute.Settings
        is AppRoute.ProviderDetail -> AppRoute.LargeModels
        AppRoute.Agent -> AppRoute.Agents
        AppRoute.AgentModel -> AppRoute.Agent
        AppRoute.ChildAgents -> AppRoute.Agents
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
    /** Non-null only on the assistant row that currently owns Director activity. */
    val activePhase: DirectorPhase? = null,
)

enum class FunctionItem { TASKS, SETTINGS }

object UiLogic {
    /** Sending depends only on the draft; Director activity never disables a new prompt. */
    fun canSend(draft: String): Boolean = draft.isNotBlank()

    /** Tasks and Settings are the only app destinations in the function sheet. */
    val functionItems: List<FunctionItem> = listOf(
        FunctionItem.TASKS,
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

    /** Active tasks preserve the Node's creation order; completed/failed tasks form the history. */
    fun currentWorkers(workers: List<WorkerSnapshot>): List<WorkerSnapshot> =
        orderWorkers(workers).filter { it.status in ACTIVE_WORKER_STATUSES }

    fun historyWorkers(workers: List<WorkerSnapshot>): List<WorkerSnapshot> =
        orderWorkers(workers).filterNot { it.status in ACTIVE_WORKER_STATUSES }

    const val WORKER_HISTORY_PAGE_SIZE: Int = 5

    fun historyPageCount(history: List<WorkerSnapshot>): Int =
        maxOf(1, (history.size + WORKER_HISTORY_PAGE_SIZE - 1) / WORKER_HISTORY_PAGE_SIZE)

    fun historyPage(history: List<WorkerSnapshot>, page: Int): List<WorkerSnapshot> {
        val safePage = page.coerceIn(1, historyPageCount(history))
        val from = (safePage - 1) * WORKER_HISTORY_PAGE_SIZE
        return history.drop(from).take(WORKER_HISTORY_PAGE_SIZE)
    }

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
     * Persisted rows plus one active assistant row. While the Director is active that row exists
     * even before text arrives, follows [activeAssistantId] through streaming and tool execution,
     * and loses its phase marker as soon as the round becomes idle. Model reasoning is never
     * mapped into the visible timeline.
     *
     * The inactive streaming fallback is kept for replay/tests: only a final assistant row for the
     * same text suppresses it; stopped/error rows can never hide a live response.
     */
    fun mergeTimeline(
        messages: List<TimelineMessageEntity>,
        streamingText: String,
        directorActive: Boolean = false,
        directorPhase: DirectorPhase = DirectorPhase.THINKING,
        activeAssistantId: String? = null,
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

        if (directorActive) {
            val activeId = activeAssistantId ?: STREAMING_ITEM_ID
            val activeIndex = items.indexOfLast {
                it.id == activeId && it.role == ChatStore.ROLE_ASSISTANT
            }
            if (activeIndex >= 0) {
                val current = items[activeIndex]
                items[activeIndex] = current.copy(
                    content = streamingText.ifBlank { current.content },
                    activePhase = directorPhase,
                )
            } else {
                items += TimelineItem(
                    id = activeId,
                    role = ChatStore.ROLE_ASSISTANT,
                    kind = ChatStore.KIND_CHAT,
                    content = streamingText,
                    createdAt = Long.MAX_VALUE,
                    status = ChatStore.STATUS_STREAMING,
                    streaming = true,
                    activePhase = directorPhase,
                )
            }
            return items
        }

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

    /** Fallback id of the transient pending/streaming row; persisted rows never use this id. */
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
    val directorPhase: DirectorPhase = DirectorPhase.THINKING,
    val streamingText: String = "",
    val todo: List<TodoEntity> = emptyList(),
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
    /** Per-provider saved-key presence, keyed by provider id. */
    val providerKeyPresent: Map<String, Boolean> = emptyMap(),
    /** Per-provider key values loaded for the Large models editor, keyed by provider id. */
    val providerKeyLoaded: Map<String, String> = emptyMap(),
    val providerKeysLoadedReady: Boolean = false,
    /** Per-provider account usage/quota state loaded through the injected Director gateway. */
    val providerUsage: Map<String, ProviderUsageState> = emptyMap(),
    /** Provider id whose connection test is running, or null. */
    val keyTestRunning: String? = null,
    /** Per-provider connection-test results. */
    val keyTestStatus: Map<String, UiText> = emptyMap(),
    val pairing: Boolean = false,
    val pairingOrigin: String? = null,
    val pairingError: UiText? = null,
    val pairingResetRequired: Boolean = false,
    val pendingTaskCancel: PendingTaskCancelRequest? = null,
    val message: UiText? = null,
) {
    fun worker(workerId: String): WorkerSnapshot? = workers.firstOrNull { it.id == workerId }
}
