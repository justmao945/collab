package app.collab.net

import app.collab.data.NodeSyncCache
import app.collab.data.WorkerActivityTracker
import app.collab.data.WorkerSummaryStore
import app.collab.model.ACTIVE_WORKER_STATUSES
import app.collab.model.NodeIdentity
import app.collab.model.NodeInfo
import app.collab.model.PairedNode
import app.collab.model.RemoteNodeCachePolicy
import app.collab.model.TERMINAL_WORKER_STATUSES
import app.collab.model.WorkerSummary
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collectLatest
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
 * Foreground-only Agent Node poller. Workers are in-memory summaries; no events, WebSocket, epoch,
 * cursor or background push exist. Active work polls about every 2s, idle about every 15s; resume,
 * pairing changes, route entry and manual sync perform an immediate full reconciliation.
 */
class NodeSyncController(
    private val scope: CoroutineScope,
    private val cache: NodeSyncCache,
    private val activityTracker: WorkerActivityTracker,
    private val workers: WorkerSummaryStore,
    private val gateway: NodeGateway,
    private val foreground: StateFlow<Boolean>,
    private val onWorkerTerminal: suspend (WorkerSummary) -> Unit,
    private val clock: () -> Long = System::currentTimeMillis,
    private val activePollMs: Long = ACTIVE_POLL_MS,
    private val idlePollMs: Long = IDLE_POLL_MS,
) {
    private val mutex = Mutex()
    private val _status = MutableStateFlow(SyncStatus())
    val status: StateFlow<SyncStatus> = _status.asStateFlow()

    private val _nodeInfo = MutableStateFlow<NodeInfo?>(null)
    val nodeInfo: StateFlow<NodeInfo?> = _nodeInfo.asStateFlow()

    private val watchedWorkerId = MutableStateFlow<String?>(null)
    private var syncJob: Job? = null

    fun start(pairedFlow: Flow<PairedNode?>) {
        syncJob?.cancel()
        syncJob = scope.launch {
            var activeIdentity: NodeIdentity? = null
            combine(pairedFlow, foreground) { paired, active -> paired to active }
                .distinctUntilChanged()
                .collectLatest { (paired, active) ->
                    if (paired == null) {
                        activeIdentity = null
                        workers.clear()
                        activityTracker.setTrackedActiveWorkers(null)
                        _nodeInfo.value = null
                        _status.value = SyncStatus()
                        return@collectLatest
                    }
                    if (!active) {
                        _status.update { it.copy(syncing = false) }
                        return@collectLatest
                    }
                    val identity = RemoteNodeCachePolicy.identity(paired)
                    if (activeIdentity != identity) {
                        activeIdentity = identity
                        workers.clear()
                        _nodeInfo.value = null
                    }
                    runPollLoop(paired)
                }
        }
    }

    fun stop() {
        syncJob?.cancel()
        syncJob = null
        _status.value = SyncStatus()
        _nodeInfo.value = null
        watchedWorkerId.value = null
    }

    /** Called by ViewModel while a WorkerDetail screen is open; clears on leaving the route. */
    fun watchWorker(workerId: String?) {
        watchedWorkerId.value = workerId
    }

    /** Immediate full reconciliation for manual sync, route entry, create/steer/abort and resume. */
    suspend fun refreshNow(): Result<Unit> {
        val paired = cache.getPaired() ?: return Result.failure(IllegalStateException("Not paired"))
        val result = try {
            mutex.withLock { refreshLocked(paired, markSyncing = true) }
            Result.success(Unit)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Result.failure(e)
        }
        return result
    }

    /** Refreshes one WorkerSummary detail, e.g. from an open detail screen. */
    suspend fun refreshWorker(workerId: String): Result<Unit> {
        val paired = cache.getPaired() ?: return Result.failure(IllegalStateException("Not paired"))
        val connection = paired.toConnection()
        val identity = RemoteNodeCachePolicy.identity(paired)
        return try {
            mutex.withLock {
                val detail = gateway.getWorker(connection, workerId)
                if (!RemoteNodeCachePolicy.ownsCache(cache.getPaired(), identity.nodeId, identity.deviceId)) {
                    return@withLock
                }
                val tracked = observedTrackedActive(identity)
                val previous = workers.get(workerId)
                val wasActive = previous?.status in ACTIVE_WORKER_STATUSES || workerId in tracked
                workers.upsertDetail(detail)
                if (wasActive && detail.status in TERMINAL_WORKER_STATUSES) {
                    // Propagate failure so the tracked active id survives for the next retry;
                    // ChatStore's trigger key dedupes a retry after a partially completed wake.
                    onWorkerTerminal(detail)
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

    private suspend fun runPollLoop(paired: PairedNode) {
        while (currentCoroutineContext().isActive) {
            try {
                mutex.withLock { refreshLocked(paired, markSyncing = false) }
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                // Keep the previous summaries and status error; the next foreground poll retries.
            }
            if (!currentCoroutineContext().isActive) break
            val delayMs = if (workers.snapshot().any { it.status in ACTIVE_WORKER_STATUSES }) {
                activePollMs
            } else {
                idlePollMs
            }
            delay(delayMs)
        }
    }

    private suspend fun refreshLocked(target: PairedNode, markSyncing: Boolean) {
        if (markSyncing) {
            _status.update { current ->
                if (current.syncing) current else current.copy(syncing = true)
            }
        }
        try {
            val connection = target.toConnection()
            val identity = RemoteNodeCachePolicy.identity(target)
            val info = gateway.getNode(connection)
            if (info.nodeId != target.nodeId) {
                throw NodeException(0, "node_identity_mismatch", "Agent Node identity changed at this address.")
            }
            if (!owns(identity)) {
                _status.update { it.copy(syncing = false) }
                return
            }
            _nodeInfo.value = info
            val projects = gateway.getProjects(connection)
            val agents = gateway.getAgents(connection)
            val workerMutationVersion = workers.mutationVersion
            var list = fetchAllWorkers(connection)
            val watched = watchedWorkerId.value
            if (!watched.isNullOrBlank() && list.any { it.id == watched }) {
                val detail = try {
                    gateway.getWorker(connection, watched)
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
                _status.update { it.copy(syncing = false) }
                return
            }
            val trackedActive = observedTrackedActive(identity)
            val inMemoryActive = workers.snapshot()
                .filter { it.status in ACTIVE_WORKER_STATUSES }
                .map { it.id }
                .toSet()
            val activeBefore = trackedActive + inMemoryActive
            if (!workers.replaceAuthoritativeIfUnchanged(list, workerMutationVersion)) {
                // A Director/UI mutation or direct task_wait observation landed while this poll
                // was in flight. Keep that newer local state and let the next poll/catch-up
                // reconcile the worker list and active tracking.
                _status.update {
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
                // Propagate failure before persisting the new active set so the tracked id retries;
                // ChatStore's trigger key dedupes a retry after a partially completed wake.
                onWorkerTerminal(worker)
            }
            val nextActive = list
                .filter { it.status in ACTIVE_WORKER_STATUSES }
                .map { it.id }
                .toSet()
            activityTracker.updateTrackedActiveWorkers(target) { current ->
                // Preserve ids added by a concurrent Director/UI mutation during this poll while
                // retiring ids observed terminal by the fetched snapshot.
                val addedConcurrently = current - trackedActive
                nextActive + addedConcurrently
            }
            _status.update {
                it.copy(syncing = false, connected = true, lastSyncedAt = clock(), lastError = null)
            }
        } catch (e: CancellationException) {
            _status.update { it.copy(syncing = false) }
            throw e
        } catch (e: Exception) {
            _status.update {
                it.copy(syncing = false, connected = false, lastError = e.message ?: "Sync failed")
            }
            throw e
        }
    }

    private suspend fun fetchAllWorkers(connection: NodeConnection): List<WorkerSummary> {
        val all = ArrayList<WorkerSummary>()
        val seenCursors = HashSet<String>()
        var after: String? = null
        var pages = 0
        while (pages < MAX_WORKER_PAGES) {
            val page = gateway.getWorkers(connection, activeOnly = false, after = after, limit = 200)
            all += page.workers
            val next = page.nextCursor.trim()
            if (next.isBlank() || next == after || !seenCursors.add(next)) return all
            after = next
            pages++
        }
        throw NodeException(0, null, "Agent Node worker list exceeded polling bound.")
    }

    private suspend fun observedTrackedActive(identity: NodeIdentity): Set<String> =
        activityTracker.getTrackedActiveWorkers()
            ?.takeIf { it.nodeId == identity.nodeId && it.deviceId == identity.deviceId }
            ?.workerIds
            .orEmpty()

    private suspend fun owns(identity: NodeIdentity): Boolean =
        RemoteNodeCachePolicy.ownsCache(cache.getPaired(), identity.nodeId, identity.deviceId)

    private fun PairedNode.toConnection() = NodeConnection(
        nodeId = nodeId,
        origin = origin,
        nodeName = nodeName,
        deviceId = deviceId,
        token = token,
    )

    companion object {
        const val ACTIVE_POLL_MS = 2_000L
        const val IDLE_POLL_MS = 15_000L
        private const val MAX_WORKER_PAGES = 25
    }
}
