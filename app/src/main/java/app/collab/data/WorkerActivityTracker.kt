package app.collab.data

import app.collab.model.ACTIVE_WORKER_STATUSES
import app.collab.model.PairedNode
import app.collab.model.RemoteNodeCachePolicy
import app.collab.model.WorkerSummary
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.Serializable

/** Serializes read-modify-write tracker updates across callers of a tracker implementation. */
internal val trackerWriteMutex = Mutex()

/**
 * Small settings-backed metadata for the current pairing's active Worker ids only.
 * It never stores Worker outputs, briefs or summaries; ChatStore's trigger key dedupes crash retries.
 */
@Serializable
data class TrackedActiveWorkers(
    val nodeId: String,
    val deviceId: String,
    val workerIds: Set<String> = emptySet(),
)

interface WorkerActivityTracker {
    suspend fun getTrackedActiveWorkers(): TrackedActiveWorkers?

    suspend fun setTrackedActiveWorkers(value: TrackedActiveWorkers?)

    /**
     * Atomically transforms the active ids for [paired]'s identity. Production storage overrides
     * this to serialize the read/write in a Room transaction and reject stale pairings.
     */
    suspend fun updateTrackedActiveWorkers(
        paired: PairedNode,
        transform: (Set<String>) -> Set<String>,
    ): TrackedActiveWorkers? {
        val identity = RemoteNodeCachePolicy.identity(paired)
        return trackerWriteMutex.withLock {
            val existing = getTrackedActiveWorkers()
                ?.takeIf { it.nodeId == identity.nodeId && it.deviceId == identity.deviceId }
                ?.workerIds
                .orEmpty()
            val next = TrackedActiveWorkers(
                nodeId = identity.nodeId,
                deviceId = identity.deviceId,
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
