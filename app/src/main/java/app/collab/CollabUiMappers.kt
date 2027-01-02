package app.collab

import app.collab.model.ChildAgentExecutorPrefs
import app.collab.model.NodeAgent
import app.collab.model.NodeAgentItem
import app.collab.model.NodeInfo
import app.collab.model.NodeProjectItem
import app.collab.model.PairedNode
import app.collab.model.ProjectInfo
import app.collab.model.DEFAULT_MAX_PARALLEL_TASKS
import app.collab.model.WallpaperIds
import app.collab.net.SyncStatus

internal data class NodeCollectorSnapshot(
    val pairedNodes: List<PairedNode>,
    val statuses: Map<String, SyncStatus>,
    val infos: Map<String, NodeInfo>,
    val resetRequired: Boolean,
)

internal fun buildNodeItems(
    pairedNodes: List<PairedNode>,
    agentsByNode: Map<String, List<NodeAgent>>,
    projectsByNode: Map<String, List<ProjectInfo>>,
): Pair<List<NodeAgentItem>, List<NodeProjectItem>> {
    val agents = ArrayList<NodeAgentItem>()
    val projects = ArrayList<NodeProjectItem>()
    for (node in pairedNodes) {
        val nodeName = node.nodeName.ifBlank { node.nodeId }
        for (agent in agentsByNode[node.nodeId].orEmpty()) {
            agents += NodeAgentItem(node.nodeId, nodeName, agent)
        }
        for (project in projectsByNode[node.nodeId].orEmpty()) {
            projects += NodeProjectItem(node.nodeId, nodeName, project)
        }
    }
    return agents to projects
}

internal fun mergeNodeStatuses(
    previous: CollabUiState,
    pairedNodes: List<PairedNode>,
    statuses: Map<String, SyncStatus>,
): Map<String, SyncStatus> = pairedNodes.associate { node ->
    val previousPaired = previous.pairedNodes.firstOrNull { it.nodeId == node.nodeId }
    val previousStatus = previous.syncStatusByNode[node.nodeId] ?: SyncStatus()
    node.nodeId to mergeUiSyncStatus(
        previousPaired,
        previousStatus,
        node,
        statuses[node.nodeId] ?: SyncStatus(),
    )
}

internal fun CollabUiState.clearedAfterReset(customWallpaperAvailable: Boolean): CollabUiState = copy(
    loading = false,
    databaseFailure = null,
    timeline = emptyList(),
    todo = emptyList(),
    workers = emptyList(),
    workerBriefs = emptyMap(),
    workerNodeIds = emptyMap(),
    agents = emptyList(),
    providerQuotas = emptyMap(),
    childAgentExecutor = ChildAgentExecutorPrefs.default(),
    maxParallelTasks = DEFAULT_MAX_PARALLEL_TASKS,
    builtinTierModelOverrides = emptyMap(),
    nodeModelProviders = emptyMap(),
    projects = emptyList(),
    pairedNodes = emptyList(),
    syncStatusByNode = emptyMap(),
    nodeInfoByNode = emptyMap(),
    nodeRoutes = emptyMap(),
    lastPromptTokens = null,
    lastCachedPromptTokens = null,
    childAgentDetail = null,
    childAgentDetailLoading = false,
    childAgentDetailError = null,
    wallpaper = WallpaperIds.DEFAULT,
    customWallpaperAvailable = customWallpaperAvailable,
    wallpaperImporting = false,
    pairingOrigin = null,
    pairingResetRequired = false,
    pendingTaskCancel = null,
    pendingNodeSelection = null,
    memory = app.collab.data.MemoryData(),
    schedules = emptyList(),
    draft = "",
)
