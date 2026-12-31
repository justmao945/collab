package app.collab.director

import app.collab.data.NodeDataStore
import app.collab.data.WorkerSummaryStore
import app.collab.model.ChildAgentExecutorId
import app.collab.model.ChildAgentTier
import app.collab.model.NodeAgent
import app.collab.model.agentFor
import app.collab.model.NodeConnection
import app.collab.model.NodeIdentity
import app.collab.model.PairedNode
import app.collab.model.ProjectInfo
import app.collab.model.RemoteNodeCachePolicy
import app.collab.model.WorkerSummary
import app.collab.model.toConnection
import app.collab.net.NodeException
import app.collab.net.NodeGateway
import app.collab.net.NodeRouter
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/** A resolved worker and, when fetched, the channel connection that produced it. */
internal data class ResolvedWorker(
    val nodeId: String,
    val worker: WorkerSummary? = null,
    val connection: NodeConnection? = null,
)

/**
 * Multi-node Director routing and lookup helpers. Every remote call goes through the shared
 * LAN-first router and re-checks pairing ownership before and after the request.
 */
internal class DirectorNodeResolver(
    private val cache: NodeDataStore,
    private val workers: WorkerSummaryStore,
    private val gateway: NodeGateway,
    private val router: NodeRouter,
) {
    suspend fun pairedNodes(): List<PairedNode> {
        val paired = cache.listPaired()
        if (paired.isEmpty()) throw MissingPairingException()
        return paired
    }

    suspend fun <T> routeOnNode(
        nodeId: String,
        expectedDeviceId: String? = null,
        call: suspend (NodeConnection) -> T,
    ): Pair<T, NodeConnection> {
        val paired = cache.getPaired(nodeId) ?: throw MissingPairingException()
        if (paired.endpoints.isEmpty()) throw MissingPairingException()
        if (expectedDeviceId != null && paired.deviceId != expectedDeviceId) throw pairingChanged()
        return router.run(paired.nodeId, paired.endpoints) { endpoint ->
            val connection = paired.toConnection(endpoint)
            gateway.connect(connection)
            if (expectedDeviceId != null && connection.deviceId != expectedDeviceId) throw pairingChanged()
            ownedPaired(connection)
            val result = call(connection)
            ownedPaired(connection)
            result to connection
        }
    }

    suspend fun openConnection(nodeId: String, expectedDeviceId: String? = null): NodeConnection {
        val paired = cache.getPaired(nodeId) ?: throw MissingPairingException()
        if (paired.endpoints.isEmpty()) throw MissingPairingException()
        if (expectedDeviceId != null && paired.deviceId != expectedDeviceId) throw pairingChanged()
        return router.run(paired.nodeId, paired.endpoints) { endpoint ->
            val connection = paired.toConnection(endpoint)
            gateway.connect(connection)
            if (expectedDeviceId != null && connection.deviceId != expectedDeviceId) throw pairingChanged()
            ownedPaired(connection)
            connection
        }
    }

    suspend fun ownedPaired(connection: NodeConnection): PairedNode {
        val paired = cache.getPaired(connection.nodeId)
        if (!RemoteNodeCachePolicy.ownsCache(paired, connection.nodeId, connection.deviceId)) {
            throw pairingChanged()
        }
        return paired!!
    }

    /** Fills both per-node lists when this node's in-memory catalog is empty or incomplete. */
    suspend fun ensureCatalog(node: PairedNode) {
        val nodeId = node.nodeId
        if (cache.catalog.projects(nodeId).isNotEmpty() && cache.catalog.agents(nodeId).isNotEmpty()) {
            val current = cache.getPaired(nodeId) ?: throw MissingPairingException()
            if (!RemoteNodeCachePolicy.ownsCache(current, nodeId, node.deviceId)) throw pairingChanged()
            return
        }
        val (result, connection) = routeOnNode(nodeId) { connection ->
            gateway.getProjects(connection) to gateway.getAgents(connection)
        }
        val identity = identity(connection)
        if (!cache.replaceProjectsOwnedBy(identity, result.first)) throw pairingChanged()
        if (!cache.replaceAgentsOwnedBy(identity, result.second)) throw pairingChanged()
    }

    /**
     * Matches one node's catalog row for (tier, executor); a node lacking that executor row is
     * not a candidate.
     */
    suspend fun resolveTaskCandidates(
        nodeId: String?,
        projectId: String,
        tier: ChildAgentTier,
        executor: ChildAgentExecutorId,
    ): List<NodeTaskCandidate> {
        val all = pairedNodes()
        val scoped = if (nodeId == null) all else all.filter { it.nodeId == nodeId }
        val candidates = ArrayList<NodeTaskCandidate>()
        for (node in scoped) {
            ensureCatalog(node)
            val project = cache.catalog.projects(node.nodeId).firstOrNull { it.id == projectId } ?: continue
            val agent = cache.catalog.agents(node.nodeId).agentFor(tier, executor) ?: continue
            candidates += candidate(node, project, agent)
        }
        return candidates
    }

    suspend fun availableTaskCandidates(
        projectId: String,
        tier: ChildAgentTier,
        executor: ChildAgentExecutorId,
    ): List<NodeTaskCandidate> {
        val all = pairedNodes()
        val candidates = ArrayList<NodeTaskCandidate>()
        for (node in all) {
            ensureCatalog(node)
            val project = cache.catalog.projects(node.nodeId).firstOrNull { it.id == projectId } ?: continue
            val agent = cache.catalog.agents(node.nodeId).agentFor(tier, executor) ?: continue
            candidates += candidate(node, project, agent)
        }
        return candidates
    }

    suspend fun resolveProjectNode(projectId: String, nodeId: String?): PairedNode {
        val all = pairedNodes()
        if (nodeId != null) {
            return all.firstOrNull { it.nodeId == nodeId }
                ?: throw NodeException(404, "not_found", "No paired Agent Node with id $nodeId.")
        }
        val matches = ArrayList<Pair<PairedNode, ProjectInfo>>()
        for (node in all) {
            ensureCatalog(node)
            val project = cache.catalog.projects(node.nodeId).firstOrNull { it.id == projectId } ?: continue
            matches += node to project
        }
        return when (matches.size) {
            0 -> throw NodeException(404, "not_found", "Project '$projectId' was not found on any paired Agent Node.")
            1 -> matches.single().first
            else -> throw ToolErrorException(
                "node_ambiguous",
                "Project '$projectId' exists on multiple Agent Nodes; specify nodeId.",
                matches.map { (node, project) -> projectCandidateJson(node, project) },
            )
        }
    }

    suspend fun resolveWorker(
        workerId: String,
        fetchOnKnownNode: Boolean,
        slots: Semaphore? = null,
    ): ResolvedWorker {
        val all = pairedNodes()
        val known = workers.nodeIdFor(workerId)
        if (known != null && all.any { it.nodeId == known }) {
            if (!fetchOnKnownNode) return ResolvedWorker(known)
            val (worker, connection) = withSlot(slots) {
                routeOnNode(known) { gateway.getWorker(it, workerId) }
            }
            return ResolvedWorker(known, worker, connection)
        }
        val hits = coroutineScope {
            all.map { node ->
                async {
                    try {
                        val (worker, connection) = withSlot(slots) {
                            routeOnNode(node.nodeId) { gateway.getWorker(it, workerId) }
                        }
                        Triple(node, worker, connection)
                    } catch (e: NodeException) {
                        if (e.status == 404) null else throw e
                    }
                }
            }.awaitAll().filterNotNull()
        }
        return when (hits.size) {
            0 -> throw NodeException(404, "unknown_task", "Unknown task id: $workerId")
            1 -> hits.single().let { ResolvedWorker(it.first.nodeId, it.second, it.third) }
            else -> throw ToolErrorException(
                "node_ambiguous",
                "Worker '$workerId' exists on multiple Agent Nodes.",
                hits.map { (node, worker, _) -> workerCandidateJson(node, worker) },
            )
        }
    }

    fun taskCandidateJson(candidate: NodeTaskCandidate): JsonObject = candidate.toComboJson()

    fun candidate(
        node: PairedNode,
        project: ProjectInfo,
        agent: NodeAgent,
    ): NodeTaskCandidate = NodeTaskCandidate(
        nodeId = node.nodeId,
        nodeName = node.nodeName,
        projectId = project.id,
        projectName = project.name.ifBlank { project.id },
        profileId = agent.id,
        profileName = agent.name.ifBlank { agent.id },
    )

    private suspend fun <T> withSlot(slots: Semaphore?, block: suspend () -> T): T =
        if (slots == null) block() else slots.withPermit { block() }

    private fun identity(connection: NodeConnection) =
        NodeIdentity(connection.nodeId.trim(), connection.deviceId)

    private fun pairingChanged(): NodeException =
        NodeException(0, "pairing_changed", "Agent Node pairing changed during the request.")

    private fun workerCandidateJson(node: PairedNode, worker: WorkerSummary): JsonObject =
        buildJsonObject {
            put("nodeId", node.nodeId)
            put("nodeName", node.nodeName)
            put("workerId", worker.id)
            put("workerName", worker.name)
        }

    private fun projectCandidateJson(node: PairedNode, project: ProjectInfo): JsonObject =
        buildJsonObject {
            put("nodeId", node.nodeId)
            put("nodeName", node.nodeName)
            put("projectId", project.id)
            put("projectName", project.name)
        }
}
