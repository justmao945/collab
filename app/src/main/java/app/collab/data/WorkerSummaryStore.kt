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
 * In-memory WorkerSummary list for the currently connected Node. Summaries are never persisted
 * into legacy Room worker_cache columns; a process restart starts with an empty list and fully
 * reconciles from GET /v1/workers before showing history.
 */
class WorkerSummaryStore {
    private val lock = Any()
    private val _workers = MutableStateFlow<List<WorkerSummary>>(emptyList())
    private var localMutationVersion = 0L
    val workers: StateFlow<List<WorkerSummary>> = _workers.asStateFlow()
    /** Monotonic version for local writes, so a poll cannot publish an older snapshot over them. */
    val mutationVersion: Long get() = synchronized(lock) { localMutationVersion }
    val activeCount: Flow<Int> = _workers
        .map { list -> list.count { it.status in ACTIVE_WORKER_STATUSES } }
        .distinctUntilChanged()

    /** Set by AppContainer after the sync controller exists. */
    @Volatile
    var requestCatchUpCallback: (() -> Unit)? = null

    fun snapshot(): List<WorkerSummary> = _workers.value

    fun get(id: String): WorkerSummary? = _workers.value.firstOrNull { it.id == id }

    fun clear() {
        synchronized(lock) {
            _workers.value = emptyList()
            localMutationVersion++
        }
    }

    fun replaceAuthoritative(workers: List<WorkerSummary>) {
        synchronized(lock) {
            _workers.value = workers
            localMutationVersion++
        }
    }

    /**
     * Publishes an authoritative snapshot only if no local write happened after its version was
     * observed. A stale poll returns false instead of overwriting newer mutation/detail state.
     */
    fun replaceAuthoritativeIfUnchanged(workers: List<WorkerSummary>, expectedVersion: Long): Boolean =
        synchronized(lock) {
            if (localMutationVersion != expectedVersion) return false
            _workers.value = workers
            localMutationVersion++
            true
        }

    /** Detail refresh updates an existing row in place; a new id appends in creation order. */
    fun upsertDetail(worker: WorkerSummary) {
        synchronized(lock) {
            val current = _workers.value
            val index = current.indexOfFirst { it.id == worker.id }
            _workers.value = if (index >= 0) {
                current.toMutableList().also { it[index] = worker }
            } else {
                current + worker
            }
            localMutationVersion++
        }
    }

    /**
     * Observed direct-GET merge: a terminal summary is never replaced by a stale active one, a
     * terminal observation replaces active, and otherwise the newer/equal updatedAt wins.
     */
    fun mergeObserved(worker: WorkerSummary): WorkerSummary {
        synchronized(lock) {
            val list = _workers.value
            val index = list.indexOfFirst { it.id == worker.id }
            if (index < 0) {
                _workers.value = list + worker
                localMutationVersion++
                return worker
            }
            val existing = list[index]
            val merged = mergeObservedWorker(existing, worker)
            if (merged != existing) {
                _workers.value = list.toMutableList().also { it[index] = merged }
            }
            localMutationVersion++
            return merged
        }
    }

    /**
     * Mutation-response merge: inserts only when absent and never overwrites authoritative list
     * state with a potentially stale idempotent replay; a differing existing entry requests catch-up.
     */
    fun mergeMutation(worker: WorkerSummary): WorkerSummary {
        var current: WorkerSummary
        var shouldCatchUp = false
        synchronized(lock) {
            val list = _workers.value
            val existing = list.firstOrNull { it.id == worker.id }
            if (existing == null) {
                _workers.value = list + worker
                current = worker
            } else {
                current = existing
                shouldCatchUp = existing != worker
            }
            localMutationVersion++
        }
        if (shouldCatchUp) requestCatchUpCallback?.invoke()
        return current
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
