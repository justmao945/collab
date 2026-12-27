package app.collab.data

import app.collab.model.ACTIVE_WORKER_STATUSES
import app.collab.model.PairedNode
import app.collab.model.RemoteNodeCachePolicy
import app.collab.model.WorkerSummary
import kotlinx.serialization.Serializable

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
}

/** Keeps the active-id tracker coherent after a create/steer/abort response is merged. */
suspend fun WorkerActivityTracker.trackWorkerMutation(paired: PairedNode?, worker: WorkerSummary) {
    if (paired == null) return
    val identity = RemoteNodeCachePolicy.identity(paired)
    val existing = getTrackedActiveWorkers()
        ?.takeIf { it.nodeId == identity.nodeId && it.deviceId == identity.deviceId }
        ?.workerIds
        .orEmpty()
    val next = existing.toMutableSet()
    if (worker.status in ACTIVE_WORKER_STATUSES) next.add(worker.id) else next.remove(worker.id)
    setTrackedActiveWorkers(
        TrackedActiveWorkers(
            nodeId = identity.nodeId,
            deviceId = identity.deviceId,
            workerIds = next,
        ),
    )
}
