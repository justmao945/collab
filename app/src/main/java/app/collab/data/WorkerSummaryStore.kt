package app.collab.data

import app.collab.model.ACTIVE_WORKER_STATUSES
import app.collab.model.TERMINAL_WORKER_STATUSES
import app.collab.model.WorkerSummary
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map

/**
 * In-memory WorkerSummary lists keyed by nodeId. Summaries are never persisted; each node's poll
 * publishes only into its own list/version so one node can never clobber another. The aggregated
 * `workers` flow preserves node order and is used by single-node UI while multi-node UI uses the
 * per-node accessors.
 */
class WorkerSummaryStore {
    private val lock = Any()
    private val nodeWorkers = LinkedHashMap<String, List<WorkerSummary>>()
    private val nodeVersions = HashMap<String, Long>()
    private val workerNodeIds = HashMap<String, String>()
    private val _workers = MutableStateFlow<List<WorkerSummary>>(emptyList())
    val workers: StateFlow<List<WorkerSummary>> = _workers.asStateFlow()
    val activeCount: Flow<Int> = _workers
        .map { list -> list.count { it.status in ACTIVE_WORKER_STATUSES } }
        .distinctUntilChanged()

    /** Set by AppContainer after the sync controller exists. */
    @Volatile
    var requestCatchUpCallback: (() -> Unit)? = null

    fun snapshot(nodeId: String? = null): List<WorkerSummary> = synchronized(lock) {
        if (nodeId == null) _workers.value else nodeWorkers[nodeId]?.toList().orEmpty()
    }

    fun get(id: String, nodeId: String? = null): WorkerSummary? = synchronized(lock) {
        if (nodeId != null) {
            nodeWorkers[nodeId]?.firstOrNull { it.id == id }
        } else {
            _workers.value.firstOrNull { it.id == id }
        }
    }

    /** Resolves the node that currently owns a worker id (first node in stable order). */
    fun nodeIdFor(workerId: String): String? = synchronized(lock) { workerNodeIds[workerId] }

    fun nodeIds(): List<String> = synchronized(lock) { nodeWorkers.keys.toList() }

    /** Snapshot of workerId -> owning nodeId in stable node order. */
    fun workerNodeIds(): Map<String, String> = synchronized(lock) { workerNodeIds.toMap() }

    /** Monotonic per-node version for local writes. */
    fun mutationVersion(nodeId: String): Long = synchronized(lock) { nodeVersions[nodeId] ?: 0L }

    fun clear() {
        synchronized(lock) {
            val keys = nodeVersions.keys + nodeWorkers.keys
            for (key in keys) nodeVersions[key] = (nodeVersions[key] ?: 0L) + 1L
            nodeWorkers.clear()
            publishLocked()
        }
    }

    fun clearNode(nodeId: String) {
        synchronized(lock) {
            nodeVersions[nodeId] = (nodeVersions[nodeId] ?: 0L) + 1L
            nodeWorkers.remove(nodeId)
            publishLocked()
        }
    }

    fun replaceAuthoritative(nodeId: String, workers: List<WorkerSummary>) {
        synchronized(lock) {
            nodeVersions[nodeId] = (nodeVersions[nodeId] ?: 0L) + 1L
            nodeWorkers[nodeId] = workers
            publishLocked()
        }
    }

    /**
     * Publishes an authoritative snapshot for [nodeId] only if no local write happened to that
     * node after [expectedVersion] was observed.
     */
    fun replaceAuthoritativeIfUnchanged(
        nodeId: String,
        workers: List<WorkerSummary>,
        expectedVersion: Long,
    ): Boolean = synchronized(lock) {
        if ((nodeVersions[nodeId] ?: 0L) != expectedVersion) return false
        nodeVersions[nodeId] = expectedVersion + 1L
        nodeWorkers[nodeId] = workers
        publishLocked()
        true
    }

    /** Detail refresh updates an existing row in place; a new id appends in creation order. */
    fun upsertDetail(nodeId: String, worker: WorkerSummary) {
        synchronized(lock) {
            val current = nodeWorkers[nodeId].orEmpty()
            val index = current.indexOfFirst { it.id == worker.id }
            nodeWorkers[nodeId] = if (index >= 0) {
                current.toMutableList().also { it[index] = worker }
            } else {
                current + worker
            }
            nodeVersions[nodeId] = (nodeVersions[nodeId] ?: 0L) + 1L
            publishLocked()
        }
    }

    /**
     * Observed direct-GET merge: a terminal summary is never replaced by a stale active one, a
     * terminal observation replaces active, and otherwise the newer/equal updatedAt wins.
     */
    fun mergeObserved(nodeId: String, worker: WorkerSummary): WorkerSummary {
        synchronized(lock) {
            val list = nodeWorkers[nodeId].orEmpty()
            val index = list.indexOfFirst { it.id == worker.id }
            val merged: WorkerSummary
            if (index < 0) {
                nodeWorkers[nodeId] = list + worker
                merged = worker
            } else {
                val existing = list[index]
                merged = mergeObservedWorker(existing, worker)
                if (merged != existing) {
                    nodeWorkers[nodeId] = list.toMutableList().also { it[index] = merged }
                }
            }
            nodeVersions[nodeId] = (nodeVersions[nodeId] ?: 0L) + 1L
            publishLocked()
            return merged
        }
    }

    /**
     * Mutation-response merge scoped to [nodeId]: inserts only when absent and never overwrites
     * authoritative list state with a potentially stale idempotent replay; a differing existing
     * entry requests catch-up.
     */
    fun mergeMutation(nodeId: String, worker: WorkerSummary): WorkerSummary {
        var current: WorkerSummary
        var shouldCatchUp = false
        synchronized(lock) {
            val list = nodeWorkers[nodeId].orEmpty()
            val existing = list.firstOrNull { it.id == worker.id }
            if (existing == null) {
                nodeWorkers[nodeId] = list + worker
                current = worker
                publishLocked()
            } else {
                current = existing
                shouldCatchUp = existing != worker
            }
            nodeVersions[nodeId] = (nodeVersions[nodeId] ?: 0L) + 1L
        }
        if (shouldCatchUp) requestCatchUpCallback?.invoke()
        return current
    }

    private fun publishLocked() {
        val aggregated = ArrayList<WorkerSummary>()
        workerNodeIds.clear()
        for ((nodeId, list) in nodeWorkers) {
            aggregated += list
            for (worker in list) {
                if (!workerNodeIds.containsKey(worker.id)) workerNodeIds[worker.id] = nodeId
            }
        }
        _workers.value = aggregated
    }
}

internal fun mergeObservedWorker(existing: WorkerSummary?, incoming: WorkerSummary): WorkerSummary {
    if (existing == null) return incoming
    val existingTerminal = existing.status in TERMINAL_WORKER_STATUSES
    val incomingTerminal = incoming.status in TERMINAL_WORKER_STATUSES
    if (existingTerminal && !incomingTerminal) return existing
    if (!existingTerminal && incomingTerminal) return incoming
    return if (incoming.updatedAt >= existing.updatedAt) incoming else existing
}
