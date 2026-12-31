package app.collab.net

import app.collab.data.NodeSyncCache
import app.collab.data.WorkerActivityTracker
import app.collab.data.WorkerSummaryStore
import app.collab.model.ACTIVE_WORKER_STATUSES
import app.collab.model.NodeConnection
import app.collab.model.NodeIdentity
import app.collab.model.NodeInfo
import app.collab.model.PairedNode
import app.collab.model.RemoteNodeCachePolicy
import app.collab.model.TERMINAL_WORKER_STATUSES
import app.collab.model.WorkerSummary
import app.collab.model.toConnection
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

data class SyncStatus(
    val syncing: Boolean = false,
    val connected: Boolean = false,
    val lastSyncedAt: Long = 0,
    val lastError: String? = null,
)

/**
 * Multi-node poller: one independent loop/status/nodeInfo per paired node. Workers, catalogs,
 * completion detection and active tracking are scoped per node. Active nodes poll about every 2 s
 * while idle nodes poll about every 15 s; unpairing stops the loop and drops its data. When the app
 * leaves the foreground while work is still active, polling continues for a bounded grace window
 * (3 minutes) so quick completions still trigger the Director.
 */
class MultiNodeSyncController(
    private val scope: CoroutineScope,
    private val cache: NodeSyncCache,
    private val activityTracker: WorkerActivityTracker,
    private val workers: WorkerSummaryStore,
    private val gateway: NodeGateway,
    private val foreground: StateFlow<Boolean>,
    private val onWorkerTerminal: suspend (nodeId: String, WorkerSummary) -> Unit,
    private val clock: () -> Long = System::currentTimeMillis,
    private val router: NodeRouter = NodeRouter(),
    private val activePollMs: Long = ACTIVE_POLL_MS,
    private val idlePollMs: Long = IDLE_POLL_MS,
    private val backgroundGraceMs: Long = BACKGROUND_GRACE_MS,
) {
    private val stateLock = Any()
    private val _statuses = MutableStateFlow<Map<String, SyncStatus>>(emptyMap())
    val statuses: StateFlow<Map<String, SyncStatus>> = _statuses.asStateFlow()
    private val _nodeInfos = MutableStateFlow<Map<String, NodeInfo>>(emptyMap())
    val nodeInfos: StateFlow<Map<String, NodeInfo>> = _nodeInfos.asStateFlow()

    private val watchedWorkerId = MutableStateFlow<String?>(null)
    private var syncJob: Job? = null
    private var graceJob: Job? = null
    @Volatile
    private var latestPaired: List<PairedNode> = emptyList()
    private val nodeJobs = HashMap<String, Job>()
    private val nodeTargets = HashMap<String, PairedNode>()
    private val identities = HashMap<String, NodeIdentity>()
    private val mutexes = HashMap<String, Mutex>()

    fun start(pairedFlow: Flow<List<PairedNode>>) {
        syncJob?.cancel()
        cancelGrace()
        syncJob = scope.launch {
            var lastForeground = foreground.value
            combine(pairedFlow, foreground) { paired, active -> paired to active }
                .distinctUntilChanged()
                .collect { (paired, active) ->
                    latestPaired = paired
                    when {
                        active -> {
                            cancelGrace()
                            reconcile(paired, true)
                        }
                        lastForeground && shouldKeepGrace(paired) -> {
                            // Grace window after the app leaves foreground with active work.
                            reconcile(paired, true)
                            if (graceJob?.isActive != true) {
                                graceJob = scope.launch {
                                    delay(backgroundGraceMs)
                                    reconcile(latestPaired, false)
                                }
                            }
                        }
                        graceJob?.isActive == true -> reconcile(paired, true)
                        else -> reconcile(paired, false)
                    }
                    lastForeground = active
                }
        }
    }

    fun stop() {
        syncJob?.cancel()
        syncJob = null
        cancelGrace()
        val jobs = synchronized(stateLock) {
            val snapshot = nodeJobs.values.toList()
            nodeJobs.clear()
            nodeTargets.clear()
            identities.clear()
            mutexes.clear()
            snapshot
        }
        jobs.forEach { it.cancel() }
        _statuses.value = emptyMap()
        _nodeInfos.value = emptyMap()
        watchedWorkerId.value = null
    }

    /** Called by ViewModel while a WorkerDetail screen is open; clears on leaving the route. */
    fun watchWorker(workerId: String?) {
        watchedWorkerId.value = workerId
    }

    /** Immediate full reconciliation for manual sync, route entry, create/steer/abort and resume. */
    suspend fun refreshNow(): Result<Unit> {
        val paired = cache.listPaired()
        if (paired.isEmpty()) return Result.failure(IllegalStateException("Not paired"))
        var failure: Throwable? = null
        for (node in paired) {
            val result = refreshNode(node, markSyncing = true)
            if (result.isFailure && failure == null) failure = result.exceptionOrNull()
        }
        return failure?.let { Result.failure(it) } ?: Result.success(Unit)
    }

    suspend fun refreshNow(nodeId: String): Result<Unit> {
        val node = cache.getPaired(nodeId)
            ?: return Result.failure(IllegalStateException("Not paired"))
        return refreshNode(node, markSyncing = true)
    }

    private suspend fun refreshNode(node: PairedNode, markSyncing: Boolean): Result<Unit> = try {
        mutexFor(node.nodeId).withLock { refreshLocked(node, markSyncing) }
        Result.success(Unit)
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        Result.failure(e)
    }

    /** Refreshes one WorkerSummary detail, e.g. from an open detail screen or task_wait. */
    suspend fun refreshWorker(workerId: String, nodeId: String? = null): Result<Unit> {
        val ownerNodeId = nodeId ?: workers.nodeIdFor(workerId)
            ?: cache.listPaired().firstOrNull()?.nodeId
        val paired = ownerNodeId?.let { cache.getPaired(it) }
            ?: return Result.failure(IllegalStateException("Not paired"))
        val identity = RemoteNodeCachePolicy.identity(paired)
        return try {
            mutexFor(paired.nodeId).withLock {
                val detail = routed(paired) { connection -> gateway.getWorker(connection, workerId) }
                if (!owns(identity)) return@withLock
                val tracked = observedTrackedActive(identity)
                val previous = workers.get(workerId, paired.nodeId)
                val wasActive = previous?.status in ACTIVE_WORKER_STATUSES || workerId in tracked
                workers.upsertDetail(paired.nodeId, detail)
                if (wasActive && detail.status in TERMINAL_WORKER_STATUSES) {
                    onWorkerTerminal(paired.nodeId, detail)
                }
                val active = detail.status in ACTIVE_WORKER_STATUSES
                activityTracker.updateTrackedActiveWorkers(paired) { current ->
                    if (active) current + workerId else current - workerId
                }
            }
            Result.success(Unit)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Result.failure(e)
        }
    }

    private fun cancelGrace() {
        graceJob?.cancel()
        graceJob = null
    }

    private suspend fun shouldKeepGrace(paired: List<PairedNode>): Boolean {
        if (backgroundGraceMs <= 0L) return false
        if (workers.snapshot().any { it.status in ACTIVE_WORKER_STATUSES }) return true
        for (node in paired) {
            val identity = RemoteNodeCachePolicy.identity(node)
            val tracked = activityTracker.getTrackedActiveWorkers(identity.nodeId, identity.deviceId)
            if (!tracked?.workerIds.isNullOrEmpty()) return true
        }
        return false
    }

    private suspend fun reconcile(pairedList: List<PairedNode>, active: Boolean) {
        val byId = pairedList.associateBy { it.nodeId }
        val canceled = ArrayList<Job>()
        val lostIdentities = ArrayList<NodeIdentity>()
        val started = ArrayList<PairedNode>()
        synchronized(stateLock) {
            val knownIds = identities.keys.toSet() + nodeTargets.keys
            for (nodeId in knownIds) {
                if (nodeId !in byId) {
                    identities.remove(nodeId)?.let { lostIdentities += it }
                    nodeTargets.remove(nodeId)
                    nodeJobs.remove(nodeId)?.let { canceled += it }
                }
            }
            for (node in pairedList) {
                val nodeId = node.nodeId
                val identity = RemoteNodeCachePolicy.identity(node)
                val oldIdentity = identities[nodeId]
                if (oldIdentity != null && oldIdentity != identity) {
                    lostIdentities += oldIdentity
                    nodeJobs.remove(nodeId)?.let { canceled += it }
                    nodeTargets.remove(nodeId)
                    identities[nodeId] = identity
                } else if (oldIdentity == null) {
                    identities[nodeId] = identity
                }
                val oldTarget = nodeTargets[nodeId]
                if (active) {
                    if (oldTarget != node || nodeJobs[nodeId]?.isActive != true) {
                        nodeJobs.remove(nodeId)?.let { canceled += it }
                        nodeTargets[nodeId] = node
                        started += node
                    }
                } else {
                    nodeJobs.remove(nodeId)?.let { canceled += it }
                    nodeTargets[nodeId] = node
                }
            }
        }
        canceled.forEach { it.cancel() }
        for (identity in lostIdentities) {
            workers.clearNode(identity.nodeId)
            cache.catalog.clear(identity.nodeId)
            removeNodeState(identity.nodeId)
            activityTracker.clearTrackedActiveWorkers(identity.nodeId, identity.deviceId)
        }
        if (!active) {
            _statuses.update { map ->
                map.mapValues { (_, status) ->
                    if (status.syncing) status.copy(syncing = false) else status
                }
            }
            return
        }
        started.forEach { launchNodeJob(it) }
    }

    private fun launchNodeJob(node: PairedNode) {
        val nodeId = node.nodeId
        val job = scope.launch {
            while (currentCoroutineContext().isActive) {
                val target = currentTarget(nodeId) ?: break
                try {
                    mutexFor(nodeId).withLock { refreshLocked(target, markSyncing = false) }
                } catch (e: CancellationException) {
                    throw e
                } catch (_: Exception) {
                    // Keep previous summaries and status error; the next poll retries.
                }
                if (!currentCoroutineContext().isActive) break
                val delayMs = if (workers.snapshot(nodeId).any { it.status in ACTIVE_WORKER_STATUSES }) {
                    activePollMs
                } else {
                    idlePollMs
                }
                delay(delayMs)
            }
        }
        synchronized(stateLock) {
            nodeJobs[nodeId]?.takeIf { it !== job }?.cancel()
            nodeJobs[nodeId] = job
        }
    }

    private suspend fun refreshLocked(target: PairedNode, markSyncing: Boolean) {
        val nodeId = target.nodeId
        if (markSyncing) {
            updateStatus(nodeId) { if (it.syncing) it else it.copy(syncing = true) }
        }
        try {
            val identity = RemoteNodeCachePolicy.identity(target)
            val info = routed(target) { connection -> gateway.getNode(connection) }
            if (info.nodeId != target.nodeId) {
                throw NodeException(0, "node_identity_mismatch", "Agent Node identity changed at this address.")
            }
            if (!owns(identity)) {
                updateStatus(nodeId) { it.copy(syncing = false) }
                return
            }
            _nodeInfos.update { map ->
                if (map[nodeId] == info) map else map + (nodeId to info)
            }
            val projects = routed(target) { connection -> gateway.getProjects(connection) }
            val agents = routed(target) { connection -> gateway.getAgents(connection) }
            val workerMutationVersion = workers.mutationVersion(nodeId)
            var list = fetchAllWorkers(target)
            val watched = watchedWorkerId.value
            if (!watched.isNullOrBlank() && list.any { it.id == watched }) {
                val detail = try {
                    routed(target) { connection -> gateway.getWorker(connection, watched) }
                } catch (e: CancellationException) {
                    throw e
                } catch (_: Exception) {
                    null
                }
                if (detail != null) {
                    list = list.map { if (it.id == detail.id) detail else it }
                }
            }
            if (!owns(identity) || !cache.replaceRemoteDataOwnedBy(identity, projects, agents)) {
                updateStatus(nodeId) { it.copy(syncing = false) }
                return
            }
            val trackedActive = observedTrackedActive(identity)
            val inMemoryActive = workers.snapshot(nodeId)
                .filter { it.status in ACTIVE_WORKER_STATUSES }
                .map { it.id }
                .toSet()
            val activeBefore = trackedActive + inMemoryActive
            if (!workers.replaceAuthoritativeIfUnchanged(nodeId, list, workerMutationVersion)) {
                updateStatus(nodeId) {
                    it.copy(
                        syncing = false,
                        connected = true,
                        lastSyncedAt = clock(),
                        lastError = null,
                    )
                }
                return
            }
            val byId = list.associateBy { it.id }
            for (workerId in activeBefore) {
                val worker = byId[workerId] ?: continue
                if (worker.status !in TERMINAL_WORKER_STATUSES) continue
                onWorkerTerminal(nodeId, worker)
            }
            val nextActive = list
                .filter { it.status in ACTIVE_WORKER_STATUSES }
                .map { it.id }
                .toSet()
            activityTracker.updateTrackedActiveWorkers(target) { current ->
                val addedConcurrently = current - trackedActive
                nextActive + addedConcurrently
            }
            updateStatus(nodeId) {
                it.copy(syncing = false, connected = true, lastSyncedAt = clock(), lastError = null)
            }
        } catch (e: CancellationException) {
            updateStatus(nodeId) { it.copy(syncing = false) }
            throw e
        } catch (e: Exception) {
            updateStatus(nodeId) {
                it.copy(syncing = false, connected = false, lastError = e.message ?: "Sync failed")
            }
            throw e
        }
    }

    private suspend fun fetchAllWorkers(target: PairedNode): List<WorkerSummary> {
        val all = ArrayList<WorkerSummary>()
        val seenCursors = HashSet<String>()
        var after: String? = null
        var pages = 0
        while (pages < MAX_WORKER_PAGES) {
            val page = routed(target) { connection ->
                gateway.getWorkers(connection, activeOnly = false, after = after, limit = 200)
            }
            all += page.workers
            val next = page.nextCursor.trim()
            if (next.isBlank() || next == after || !seenCursors.add(next)) return all
            after = next
            pages++
        }
        throw NodeException(0, null, "Agent Node worker list exceeded polling bound.")
    }

    private suspend fun <T> routed(target: PairedNode, call: suspend (NodeConnection) -> T): T =
        router.runFor(target) { endpoint ->
            val connection = target.toConnection(endpoint)
            gateway.connect(connection)
            call(connection)
        }

    private suspend fun observedTrackedActive(identity: NodeIdentity): Set<String> =
        activityTracker.getTrackedActiveWorkers(identity.nodeId, identity.deviceId)?.workerIds.orEmpty()

    private suspend fun owns(identity: NodeIdentity): Boolean =
        RemoteNodeCachePolicy.ownsCache(
            cache.getPaired(identity.nodeId),
            identity.nodeId,
            identity.deviceId,
        )

    private fun updateStatus(nodeId: String, transform: (SyncStatus) -> SyncStatus) {
        _statuses.update { map ->
            val current = map[nodeId] ?: SyncStatus()
            val next = transform(current)
            if (next == current && map.containsKey(nodeId)) map else map + (nodeId to next)
        }
    }

    private fun removeNodeState(nodeId: String) {
        _statuses.update { it - nodeId }
        _nodeInfos.update { it - nodeId }
    }

    private fun currentTarget(nodeId: String): PairedNode? =
        synchronized(stateLock) { nodeTargets[nodeId] }

    private fun mutexFor(nodeId: String): Mutex =
        synchronized(stateLock) { mutexes.getOrPut(nodeId) { Mutex() } }

    companion object {
        const val ACTIVE_POLL_MS = 2_000L
        const val IDLE_POLL_MS = 15_000L
        const val BACKGROUND_GRACE_MS = 180_000L
        private const val MAX_WORKER_PAGES = 25
    }
}
