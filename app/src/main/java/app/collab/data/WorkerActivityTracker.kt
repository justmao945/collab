package app.collab.data

import app.collab.model.ACTIVE_WORKER_STATUSES
import app.collab.model.PairedNode
import app.collab.model.WorkerSummary
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.Serializable

/** Serializes read-modify-write tracker updates across callers of a tracker implementation. */
internal val trackerWriteMutex = Mutex()

fun trackedActiveKey(nodeId: String, deviceId: String): String =
    "${nodeId.trim()}:$deviceId"

/**
 * Persisted settings metadata for active Worker ids only, keyed by nodeId+deviceId. It never
 * stores Worker outputs, briefs or summaries; ChatStore's trigger key dedupes crash retries.
 */
@Serializable
data class TrackedActiveWorkers(
    val nodeId: String,
    val deviceId: String,
    val workerIds: Set<String> = emptySet(),
)

interface WorkerActivityTracker {
    suspend fun getTrackedActiveWorkers(nodeId: String, deviceId: String): TrackedActiveWorkers?

    suspend fun listTrackedActiveWorkers(): List<TrackedActiveWorkers>

    /** Inserts/replaces one identity entry; null clears every tracked identity. */
    suspend fun setTrackedActiveWorkers(value: TrackedActiveWorkers?)

    suspend fun clearAllTrackedActiveWorkers()

    suspend fun clearTrackedActiveWorkers(nodeId: String, deviceId: String)

    /**
     * Atomically transforms the active ids for [paired]'s identity. Production storage overrides
     * this to serialize the read/write against the persisted JSON map and reject stale pairings.
     */
    suspend fun updateTrackedActiveWorkers(
        paired: PairedNode,
        transform: (Set<String>) -> Set<String>,
    ): TrackedActiveWorkers? {
        val nodeId = paired.nodeId.trim()
        return trackerWriteMutex.withLock {
            val existing = getTrackedActiveWorkers(nodeId, paired.deviceId)?.workerIds.orEmpty()
            val next = TrackedActiveWorkers(
                nodeId = nodeId,
                deviceId = paired.deviceId,
                workerIds = transform(existing),
            )
            setTrackedActiveWorkers(next)
            next
        }
    }
}

/** Keeps the active-id tracker coherent after a create/steer/abort response is merged. */
suspend fun WorkerActivityTracker.trackWorkerMutation(paired: PairedNode?, worker: WorkerSummary) {
    if (paired == null) return
    val active = worker.status in ACTIVE_WORKER_STATUSES
    updateTrackedActiveWorkers(paired) { existing ->
        if (active) existing + worker.id else existing - worker.id
    }
}
