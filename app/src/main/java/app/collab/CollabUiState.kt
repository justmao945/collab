package app.collab

import app.collab.data.ChatStore
import app.collab.data.MemoryData
import app.collab.db.TimelineMessageEntity
import app.collab.db.TodoEntity
import app.collab.director.DirectorPhase
import app.collab.director.PendingApprovalRequest
import app.collab.director.PendingNodeSelectionRequest
import app.collab.director.PendingTaskCancelRequest
import app.collab.model.DEFAULT_TOKEN_BUDGET
import app.collab.schedule.ScheduleEntry
import app.collab.model.ACTIVE_WORKER_STATUSES
import app.collab.model.AgentSettings
import app.collab.model.ChildAgentExecutorId
import app.collab.model.ChildAgentExecutorPrefs
import app.collab.model.NodeAgent
import app.collab.model.NodeAgentDetail
import app.collab.model.NodeAgentItem
import app.collab.model.NodeEndpoint
import app.collab.model.NodeInfo
import app.collab.model.NodeProjectItem
import app.collab.model.PairedNode
import app.collab.model.STATUS_RUNNING
import app.collab.model.WorkerSummary
import app.collab.model.shortNodeId
import app.collab.net.SyncStatus
import app.collab.provider.ProviderQuota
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
    data class WorkerDetail(val workerId: String, val nodeId: String? = null) : AppRoute
    data object Settings : AppRoute
    data object Agents : AppRoute
    data object ChildAgents : AppRoute
    data class ChildAgentGroup(
        val executorId: String,
        val nodeId: String? = null,
    ) : AppRoute
    data class ChildAgentDetail(val agentId: String, val nodeId: String? = null) : AppRoute
    data object LargeModels : AppRoute
    data class ProviderDetail(val providerId: String) : AppRoute
    data object Agent : AppRoute
    data object AgentModel : AppRoute
    data object Wallpaper : AppRoute
    data object Node : AppRoute
    data object PairScanner : AppRoute
    data object About : AppRoute
}

object RouteCodec {
    fun encode(route: AppRoute): String = when (route) {
        AppRoute.Chat -> "chat"
        AppRoute.Tasks -> "tasks"
        is AppRoute.WorkerDetail -> route.nodeId?.let { "worker:$it:${route.workerId}" }
            ?: "worker:${route.workerId}"
        AppRoute.Settings -> "settings"
        AppRoute.Agents -> "settings:agents"
        AppRoute.ChildAgents -> "settings:agents:children"
        is AppRoute.ChildAgentGroup -> route.nodeId?.let {
            "settings:agents:children:group:$it:${route.executorId}"
        } ?: "settings:agents:children:group:${route.executorId}"
        is AppRoute.ChildAgentDetail -> route.nodeId?.let {
            "settings:agents:children:$it:${route.agentId}"
        } ?: "settings:agents:children:${route.agentId}"
        AppRoute.LargeModels -> "settings:models"
        is AppRoute.ProviderDetail -> "settings:provider:${route.providerId}"
        AppRoute.Agent -> "settings:agent"
        AppRoute.AgentModel -> "settings:agent-model"
        AppRoute.Wallpaper -> "settings:wallpaper"
        AppRoute.Node -> "settings:node"
        AppRoute.PairScanner -> "pair"
        AppRoute.About -> "settings:about"
    }

    fun decode(value: String?): AppRoute {
        val raw = value.orEmpty()
        return when {
            raw == "tasks" -> AppRoute.Tasks
            raw.startsWith("worker:") -> {
                val rest = raw.removePrefix("worker:")
                val split = rest.indexOf(':')
                if (split > 0) AppRoute.WorkerDetail(rest.substring(split + 1), rest.substring(0, split))
                else AppRoute.WorkerDetail(rest)
            }
            raw == "settings" -> AppRoute.Settings
            raw == "settings:agents" -> AppRoute.Agents
            raw == "settings:agents:children" -> AppRoute.ChildAgents
            raw.startsWith("settings:agents:children:group:") -> {
                val rest = raw.removePrefix("settings:agents:children:group:")
                val split = rest.indexOf(':')
                if (split > 0) AppRoute.ChildAgentGroup(
                    rest.substring(split + 1),
                    rest.substring(0, split),
                ) else AppRoute.ChildAgentGroup(rest)
            }
            raw.startsWith("settings:agents:children:") -> {
                val rest = raw.removePrefix("settings:agents:children:")
                val split = rest.indexOf(':')
                if (split > 0) AppRoute.ChildAgentDetail(
                    rest.substring(split + 1),
                    rest.substring(0, split),
                ) else AppRoute.ChildAgentDetail(rest)
            }
            raw == "settings:models" -> AppRoute.LargeModels
            raw.startsWith("settings:provider:") -> AppRoute.ProviderDetail(
                raw.removePrefix("settings:provider:"),
            )
            raw == "settings:agent" -> AppRoute.Agent
            raw == "settings:agent-model" -> AppRoute.AgentModel
            raw == "settings:wallpaper" -> AppRoute.Wallpaper
            raw == "settings:node" -> AppRoute.Node
            raw == "pair" -> AppRoute.PairScanner
            raw == "settings:about" -> AppRoute.About
            // Saved routes from removed Node config/child-editor screens fall back safely.
            raw == "settings:child-agents" -> AppRoute.ChildAgents
            raw.startsWith("settings:agent-edit:") -> AppRoute.Agents
            raw == "settings:node-projects" ||
                raw.startsWith("settings:node-project:") ||
                raw == "settings:node-models" ||
                raw.startsWith("settings:node-model:") ||
                raw == "settings:node-providers" ||
                raw == "settings:node-config" ||
                raw == "settings:node-devices" ||
                raw == "settings:node-logs" -> AppRoute.Node
            else -> AppRoute.Chat
        }
    }

    fun parent(route: AppRoute): AppRoute? = when (route) {
        AppRoute.Chat -> null
        AppRoute.Tasks -> AppRoute.Chat
        is AppRoute.WorkerDetail -> AppRoute.Tasks
        AppRoute.Settings -> AppRoute.Chat
        AppRoute.Agents -> AppRoute.Settings
        AppRoute.ChildAgents -> AppRoute.Agents
        is AppRoute.ChildAgentGroup -> AppRoute.ChildAgents
        is AppRoute.ChildAgentDetail -> AppRoute.ChildAgents
        AppRoute.LargeModels -> AppRoute.Settings
        is AppRoute.ProviderDetail -> AppRoute.LargeModels
        AppRoute.Agent -> AppRoute.Agents
        AppRoute.AgentModel -> AppRoute.Agent
        AppRoute.Wallpaper -> AppRoute.Settings
        AppRoute.Node -> AppRoute.Settings
        AppRoute.PairScanner -> AppRoute.Node
        AppRoute.About -> AppRoute.Settings
    }

    /** Saved Back origin for a child-agent detail opened from ChildAgents or Capabilities/Node. */
    fun childAgentOriginFor(previous: AppRoute, savedOrigin: String?): String = when (previous) {
        is AppRoute.ChildAgentDetail ->
            savedOrigin?.takeIf(::isChildAgentOrigin) ?: encode(AppRoute.ChildAgents)
        is AppRoute.ChildAgentGroup -> encode(previous)
        AppRoute.Node -> encode(AppRoute.Node)
        else -> encode(AppRoute.ChildAgents)
    }

    private fun isChildAgentOrigin(encoded: String): Boolean =
        encoded == encode(AppRoute.Node) ||
            encoded == encode(AppRoute.ChildAgents) ||
            encoded.startsWith(CHILD_AGENT_GROUP_PREFIX)

    private const val CHILD_AGENT_GROUP_PREFIX = "settings:agents:children:group:"

    /** Missing or invalid saved origin restores safely to the child-agents list. */
    fun childAgentBackParent(savedOrigin: String?): AppRoute {
        if (savedOrigin.isNullOrBlank() || !isChildAgentOrigin(savedOrigin)) {
            return AppRoute.ChildAgents
        }
        return decode(savedOrigin)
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
    val activePhase: DirectorPhase? = null,
)

enum class FunctionItem { TASKS, SETTINGS }

object UiLogic {
    fun canSend(draft: String): Boolean = draft.isNotBlank()

    val functionItems: List<FunctionItem> = listOf(FunctionItem.TASKS, FunctionItem.SETTINGS)

    fun runningBadgeCount(workers: List<WorkerSummary>): Int =
        workers.count { it.status == STATUS_RUNNING }

    /** Preserve immutable Node creation/list order; never re-sort by timestamps or ids. */
    fun orderWorkers(workers: List<WorkerSummary>): List<WorkerSummary> = workers

    fun currentWorkers(workers: List<WorkerSummary>): List<WorkerSummary> =
        orderWorkers(workers).filter { it.status in ACTIVE_WORKER_STATUSES }

    fun historyWorkers(workers: List<WorkerSummary>): List<WorkerSummary> =
        orderWorkers(workers).filterNot { it.status in ACTIVE_WORKER_STATUSES }

    const val WORKER_HISTORY_PAGE_SIZE: Int = 5

    fun historyPageCount(history: List<WorkerSummary>): Int =
        maxOf(1, (history.size + WORKER_HISTORY_PAGE_SIZE - 1) / WORKER_HISTORY_PAGE_SIZE)

    fun historyPage(history: List<WorkerSummary>, page: Int): List<WorkerSummary> {
        val safePage = page.coerceIn(1, historyPageCount(history))
        val from = (safePage - 1) * WORKER_HISTORY_PAGE_SIZE
        return history.drop(from).take(WORKER_HISTORY_PAGE_SIZE)
    }

    fun visibleAgents(agents: List<NodeAgent>): List<NodeAgent> =
        agents.filter { it.id.isNotBlank() }

    fun visibleNodeAgents(agents: List<NodeAgentItem>): List<NodeAgentItem> =
        agents.filter { it.agent.id.isNotBlank() }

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

    const val STREAMING_ITEM_ID = "__streaming__"
}

/** Collapses identical UI-visible sync states even when the internal poll clock advanced. */
internal fun mergeUiSyncStatus(
    previousPaired: PairedNode?,
    previous: SyncStatus,
    nextPaired: PairedNode?,
    next: SyncStatus,
): SyncStatus {
    val sameIdentity = previousPaired?.nodeId == nextPaired?.nodeId &&
        previousPaired?.deviceId == nextPaired?.deviceId
    if (!sameIdentity) return next
    val sameVisibleState = previous.syncing == next.syncing &&
        previous.connected == next.connected &&
        previous.lastError == next.lastError
    return if (sameVisibleState) previous else next
}

data class CollabUiState(
    val loading: Boolean = true,
    val databaseFailure: String? = null,
    val route: AppRoute = AppRoute.Chat,
    val draft: String = "",
    val timeline: List<TimelineItem> = emptyList(),
    val directorActive: Boolean = false,
    val directorPhase: DirectorPhase = DirectorPhase.THINKING,
    val streamingText: String = "",
    val todo: List<TodoEntity> = emptyList(),
    val workers: List<WorkerSummary> = emptyList(),
    val agents: List<NodeAgentItem> = emptyList(),
    val childAgentExecutor: ChildAgentExecutorId = ChildAgentExecutorPrefs.default(),
    val projects: List<NodeProjectItem> = emptyList(),
    val pairedNodes: List<PairedNode> = emptyList(),
    val syncStatusByNode: Map<String, SyncStatus> = emptyMap(),
    val nodeInfoByNode: Map<String, NodeInfo> = emptyMap(),
    val nodeRoutes: Map<String, NodeEndpoint> = emptyMap(),
    val appLockEnabled: Boolean = false,
    val workerNodeIds: Map<String, String> = emptyMap(),
    val lastPromptTokens: Long? = null,
    val childAgentDetail: NodeAgentDetail? = null,
    val childAgentDetailLoading: Boolean = false,
    val childAgentDetailError: UiText? = null,
    val wallpaper: String = "default",
    val customWallpaperAvailable: Boolean = false,
    val wallpaperImporting: Boolean = false,
    val agentSettings: AgentSettings = AgentSettings(),
    val providerKeyPresent: Map<String, Boolean> = emptyMap(),
    val providerKeyLoaded: Map<String, String> = emptyMap(),
    val providerKeysLoadedReady: Boolean = false,
    val providerUsage: Map<String, ProviderUsageState> = emptyMap(),
    val providerQuotas: Map<String, ProviderQuota> = emptyMap(),
    val keyTestRunning: String? = null,
    val keyTestStatus: Map<String, UiText> = emptyMap(),
    val pairing: Boolean = false,
    val pairingOrigin: String? = null,
    val pairingError: UiText? = null,
    val pairingResetRequired: Boolean = false,
    val pendingTaskCancel: PendingTaskCancelRequest? = null,
    val pendingNodeSelection: PendingNodeSelectionRequest? = null,
    val pendingApproval: PendingApprovalRequest? = null,
    val autoApprove: Boolean = false,
    val tokenBudget: Int = DEFAULT_TOKEN_BUDGET,
    val memory: MemoryData = MemoryData(),
    val schedules: List<ScheduleEntry> = emptyList(),
    val message: UiText? = null,
) {
    fun worker(workerId: String, nodeId: String? = null): WorkerSummary? {
        if (nodeId == null) return workers.firstOrNull { it.id == workerId }
        return workers.firstOrNull { it.id == workerId && workerNodeIds[it.id] == nodeId }
    }

    fun workerNodeId(workerId: String): String? = workerNodeIds[workerId]

    fun nodeName(nodeId: String?): String? {
        if (nodeId.isNullOrBlank()) return null
        val paired = pairedNodes.firstOrNull { it.nodeId == nodeId }
        val name = paired?.nodeName ?: nodeInfoByNode[nodeId]?.nodeName
        return name?.takeIf { it.isNotBlank() }
    }

    fun nodeLabel(nodeId: String?): String? = nodeName(nodeId) ?: nodeId?.takeIf { it.isNotBlank() }?.let(::shortNodeId)
}
