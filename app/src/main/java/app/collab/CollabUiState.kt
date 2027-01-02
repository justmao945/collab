package app.collab

import app.collab.data.ChatStore
import app.collab.data.MemoryData
import app.collab.db.TimelineMessageEntity
import app.collab.db.TodoEntity
import app.collab.director.DirectorActivityInfo
import app.collab.director.DirectorPhase
import app.collab.director.PendingNodeSelectionRequest
import app.collab.director.PendingTaskCancelRequest
import app.collab.schedule.ScheduleEntry
import app.collab.schedule.ScheduledAgentModelConfig
import app.collab.model.ACTIVE_WORKER_STATUSES
import app.collab.model.AgentSettings
import app.collab.model.ChildAgentExecutorId
import app.collab.model.ChildAgentExecutorPrefs
import app.collab.model.ChildTierModelOverride
import app.collab.model.DEFAULT_MAX_PARALLEL_TASKS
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
import app.collab.net.NodeJson
import app.collab.net.SyncStatus
import app.collab.provider.ProviderQuota
import app.collab.provider.ProviderUsage
import app.collab.provider.ReplyMetrics

sealed interface ProviderUsageState {
    data object Loading : ProviderUsageState
    data object NotConfigured : ProviderUsageState
    data object Error : ProviderUsageState
    data class Ready(val usage: ProviderUsage) : ProviderUsageState
}

enum class NavDirection { Forward, Back, Replace }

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
    data class ChildAgentTierModel(val tierId: String, val nodeId: String? = null) : AppRoute
    data object LargeModels : AppRoute
    data class ProviderDetail(val providerId: String) : AppRoute
    data object Agent : AppRoute
    data object AgentModel : AppRoute
    data object ScheduledAgent : AppRoute
    data object ScheduledAgentModel : AppRoute
    data object Wallpaper : AppRoute
    data object Memory : AppRoute
    data object Permissions : AppRoute
    data object Node : AppRoute
    data object PairScanner : AppRoute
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
        is AppRoute.ChildAgentTierModel -> route.nodeId?.let {
            "settings:agents:children-model:$it:${route.tierId}"
        } ?: "settings:agents:children-model:${route.tierId}"
        AppRoute.LargeModels -> "settings:models"
        is AppRoute.ProviderDetail -> "settings:provider:${route.providerId}"
        AppRoute.Agent -> "settings:agent"
        AppRoute.AgentModel -> "settings:agent-model"
        AppRoute.ScheduledAgent -> "settings:agents:scheduled"
        AppRoute.ScheduledAgentModel -> "settings:agents:scheduled-model"
        AppRoute.Wallpaper -> "settings:wallpaper"
        AppRoute.Memory -> "settings:memory"
        AppRoute.Permissions -> "settings:permissions"
        is Resources -> encodeResourcesRoute(route)
        ResourceCacheSettings -> "settings:resource-cache"
        is ResourcePreviewRoute -> encodeResourcePreviewRoute(route)
        AppRoute.Node -> "settings:node"
        AppRoute.PairScanner -> "pair"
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
            raw.startsWith("settings:agents:children-model:") -> {
                val rest = raw.removePrefix("settings:agents:children-model:")
                val split = rest.indexOf(':')
                if (split > 0) AppRoute.ChildAgentTierModel(
                    rest.substring(split + 1),
                    rest.substring(0, split),
                ) else AppRoute.ChildAgentTierModel(rest)
            }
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
            raw == "settings:agents:scheduled" -> AppRoute.ScheduledAgent
            raw == "settings:agents:scheduled-model" -> AppRoute.ScheduledAgentModel
            raw == "settings:wallpaper" -> AppRoute.Wallpaper
            raw == "settings:memory" -> AppRoute.Memory
            raw == "settings:permissions" -> AppRoute.Permissions
            raw == "settings:resource-cache" -> ResourceCacheSettings
            raw.startsWith("resources") -> decodeResourcesRoute(raw)
            raw.startsWith("resource-") -> decodeResourcePreviewRoute(raw)
            raw == "settings:node" -> AppRoute.Node
            raw == "pair" -> AppRoute.PairScanner
            // Saved routes from removed About and Node config/child-editor screens fall back safely.
            raw == "settings:about" -> AppRoute.Settings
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
        is AppRoute.WorkerDetail -> AppRoute.Chat
        AppRoute.Settings -> AppRoute.Chat
        AppRoute.Agents -> AppRoute.Settings
        AppRoute.ChildAgents -> AppRoute.Agents
        is AppRoute.ChildAgentGroup -> AppRoute.ChildAgents
        is AppRoute.ChildAgentDetail -> AppRoute.ChildAgents
        is AppRoute.ChildAgentTierModel -> AppRoute.ChildAgentDetail(route.tierId, route.nodeId)
        AppRoute.LargeModels -> AppRoute.Settings
        is AppRoute.ProviderDetail -> AppRoute.LargeModels
        AppRoute.Agent -> AppRoute.Agents
        AppRoute.AgentModel -> AppRoute.Agent
        AppRoute.ScheduledAgent -> AppRoute.Agents
        AppRoute.ScheduledAgentModel -> AppRoute.ScheduledAgent
        AppRoute.Wallpaper -> AppRoute.Settings
        AppRoute.Memory -> AppRoute.Settings
        AppRoute.Permissions -> AppRoute.Settings
        ResourceCacheSettings -> AppRoute.Settings
        is Resources -> AppRoute.Tasks
        is ResourcePreviewRoute -> Resources()
        AppRoute.Node -> AppRoute.Settings
        AppRoute.PairScanner -> AppRoute.Node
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
    val replyMetrics: ReplyMetrics? = null,
    val activityInfo: DirectorActivityInfo? = null,
)

enum class FunctionItem { TASKS, SETTINGS }

object UiLogic {
    fun canSend(draft: String): Boolean = draft.isNotBlank()

    val functionItems: List<FunctionItem> = listOf(FunctionItem.TASKS, FunctionItem.SETTINGS)

    fun runningBadgeCount(workers: List<WorkerSummary>): Int =
        workers.count { it.status == STATUS_RUNNING }

    /** Newest first (createdAt desc, fallback updatedAt); stable sort so progress ticks never reshuffle cards. */
    fun orderWorkers(workers: List<WorkerSummary>): List<WorkerSummary> =
        workers.sortedByDescending { if (it.createdAt > 0) it.createdAt else it.updatedAt }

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
        activeCreatedAt: Long = Long.MAX_VALUE,
        activityInfo: DirectorActivityInfo? = null,
    ): List<TimelineItem> = mergeStreamingTimeline(
        base = messages.map(::timelineItemOf).sortedBy { it.createdAt },
        streamingText = streamingText,
        directorActive = directorActive,
        directorPhase = directorPhase,
        activeAssistantId = activeAssistantId,
        activeCreatedAt = activeCreatedAt,
        activityInfo = activityInfo,
    )

    /**
     * Overlays live streaming state on persisted rows without rebuilding unchanged items, so
     * Compose keeps their identity and skips recomposing every sibling on a delta.
     */
    fun mergeStreamingTimeline(
        base: List<TimelineItem>,
        streamingText: String,
        directorActive: Boolean = false,
        directorPhase: DirectorPhase = DirectorPhase.THINKING,
        activeAssistantId: String? = null,
        activeCreatedAt: Long = Long.MAX_VALUE,
        activityInfo: DirectorActivityInfo? = null,
    ): List<TimelineItem> {
        if (directorActive) {
            val activeId = activeAssistantId ?: STREAMING_ITEM_ID
            val activeIndex = base.indexOfLast {
                it.id == activeId && it.role == ChatStore.ROLE_ASSISTANT
            }
            if (activeIndex >= 0) {
                val current = base[activeIndex]
                val updated = current.copy(
                    content = streamingText.ifBlank { current.content },
                    activePhase = directorPhase,
                    streaming = current.streaming || streamingText.isNotBlank(),
                    activityInfo = activityInfo,
                )
                if (updated == current) return base
                return base.toMutableList().also { it[activeIndex] = updated }
            }
            return insertChronologically(
                base,
                TimelineItem(
                    id = activeId,
                    role = ChatStore.ROLE_ASSISTANT,
                    kind = ChatStore.KIND_CHAT,
                    content = streamingText,
                    createdAt = activeCreatedAt,
                    status = ChatStore.STATUS_STREAMING,
                    streaming = true,
                    activePhase = directorPhase,
                    activityInfo = activityInfo,
                ),
            )
        }

        if (streamingText.isBlank()) return base
        val last = base.lastOrNull()
        val persistedFinal = last != null &&
            last.role == ChatStore.ROLE_ASSISTANT &&
            last.status == ChatStore.STATUS_COMPLETE &&
            last.content == streamingText
        if (persistedFinal) return base
        return insertChronologically(
            base,
            TimelineItem(
                id = STREAMING_ITEM_ID,
                role = ChatStore.ROLE_ASSISTANT,
                kind = ChatStore.KIND_CHAT,
                content = streamingText,
                createdAt = activeCreatedAt,
                status = ChatStore.STATUS_STREAMING,
                streaming = true,
            ),
        )
    }

    private fun insertChronologically(
        base: List<TimelineItem>,
        item: TimelineItem,
    ): List<TimelineItem> {
        val index = base.indexOfFirst { it.createdAt > item.createdAt }
        if (index < 0) return base + item
        return base.toMutableList().apply { add(index, item) }
    }

    internal fun timelineItemOf(message: TimelineMessageEntity): TimelineItem = TimelineItem(
        id = message.id,
        role = message.role,
        kind = message.kind,
        content = message.content,
        createdAt = message.createdAt,
        status = message.status,
        refId = message.refId,
        title = message.title,
        replyMetrics = message.replyMetrics?.let { raw ->
            runCatching { NodeJson.decodeFromString(ReplyMetrics.serializer(), raw) }.getOrNull()
        },
    )

    const val STREAMING_ITEM_ID = "__streaming__"
}

/**
 * Keeps the persisted row instances stable while streaming text changes. Only the streaming
 * overlay (last row) changes per delta; every read of the persisted [messages] list identity
 * remains stable.
 */
internal class TimelineMergeCache {
    private var cachedMessages: List<TimelineMessageEntity>? = null
    private var cachedBase: List<TimelineItem> = emptyList()

    fun merge(
        messages: List<TimelineMessageEntity>,
        streamingText: String,
        directorActive: Boolean = false,
        directorPhase: DirectorPhase = DirectorPhase.THINKING,
        activeAssistantId: String? = null,
        activeCreatedAt: Long = Long.MAX_VALUE,
        activityInfo: DirectorActivityInfo? = null,
    ): List<TimelineItem> {
        if (messages !== cachedMessages) {
            if (cachedMessages == null || messages != cachedMessages) {
                cachedBase = messages.map(UiLogic::timelineItemOf).sortedBy { it.createdAt }
            }
            cachedMessages = messages
        }
        return UiLogic.mergeStreamingTimeline(
            base = cachedBase,
            streamingText = streamingText,
            directorActive = directorActive,
            directorPhase = directorPhase,
            activeAssistantId = activeAssistantId,
            activeCreatedAt = activeCreatedAt,
            activityInfo = activityInfo,
        )
    }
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
    val navDirection: NavDirection = NavDirection.Forward,
    val draft: String = "",
    val timeline: List<TimelineItem> = emptyList(),
    val directorActive: Boolean = false,
    val directorPhase: DirectorPhase = DirectorPhase.THINKING,
    val streamingText: String = "",
    val todo: List<TodoEntity> = emptyList(),
    val workers: List<WorkerSummary> = emptyList(),
    val workerBriefs: Map<String, String> = emptyMap(),
    val agents: List<NodeAgentItem> = emptyList(),
    val childAgentExecutor: ChildAgentExecutorId = ChildAgentExecutorPrefs.default(),
    val maxParallelTasks: Int = DEFAULT_MAX_PARALLEL_TASKS,
    val builtinTierModelOverrides: Map<String, ChildTierModelOverride> = emptyMap(),
    val nodeModelProviders: Map<String, Boolean> = emptyMap(),
    val projects: List<NodeProjectItem> = emptyList(),
    val pairedNodes: List<PairedNode> = emptyList(),
    val syncStatusByNode: Map<String, SyncStatus> = emptyMap(),
    val nodeInfoByNode: Map<String, NodeInfo> = emptyMap(),
    val nodeRoutes: Map<String, NodeEndpoint> = emptyMap(),
    val workerNodeIds: Map<String, String> = emptyMap(),
    val lastPromptTokens: Long? = null,
    val lastCachedPromptTokens: Long? = null,
    val childAgentDetail: NodeAgentDetail? = null,
    val childAgentDetailLoading: Boolean = false,
    val childAgentDetailError: UiText? = null,
    val wallpaper: String = "default",
    val customWallpaperAvailable: Boolean = false,
    val wallpaperImporting: Boolean = false,
    val agentSettings: AgentSettings = AgentSettings(),
    val scheduledAgentModel: ScheduledAgentModelConfig = ScheduledAgentModelConfig(),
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
