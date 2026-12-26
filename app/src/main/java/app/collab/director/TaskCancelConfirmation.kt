package app.collab.director

import app.collab.model.WorkerSnapshot
import java.util.UUID
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/** Request shown in the single app-level confirmation dialog before aborting a worker. */
data class PendingTaskCancelRequest(
    val id: String,
    val workerId: String,
    val workerName: String,
    val workerBrief: String,
)

enum class TaskCancelDecision { CONFIRMED, DECLINED }

/**
 * Native confirmation bridge for model-initiated worker cancellation. The Director tool call
 * suspends here; only an explicit user confirm returns CONFIRMED and allows the abort request.
 * Declining, dismissing the dialog, or cancelling the coroutine never reaches the Agent Node abort.
 */
interface TaskCancelConfirmation {
    suspend fun request(worker: WorkerSnapshot): TaskCancelDecision
}

/** Fail-closed default for tool unit tests or any wiring without a UI bridge: never aborts. */
object DeclineTaskCancelConfirmation : TaskCancelConfirmation {
    override suspend fun request(worker: WorkerSnapshot): TaskCancelDecision =
        TaskCancelDecision.DECLINED
}

/**
 * Process-wide bridge between the serialized Director and the native confirmation dialog.
 * Cancellation of the waiting tool call clears the dialog state; stale confirm/decline calls are
 * ignored by request id. Model arguments never participate in the decision.
 */
class TaskCancelConfirmationCoordinator : TaskCancelConfirmation {
    private class Active(
        val request: PendingTaskCancelRequest,
        val deferred: CompletableDeferred<TaskCancelDecision>,
    )

    private val lock = Any()
    private var active: Active? = null
    private val _pending = MutableStateFlow<PendingTaskCancelRequest?>(null)
    val pending: StateFlow<PendingTaskCancelRequest?> = _pending.asStateFlow()

    override suspend fun request(worker: WorkerSnapshot): TaskCancelDecision {
        val workerName = worker.name.takeIf { it.isNotBlank() }
            ?: worker.brief.lineSequence().firstOrNull()?.trim()?.takeIf { it.isNotBlank() }
            ?: worker.id
        val request = PendingTaskCancelRequest(
            id = UUID.randomUUID().toString(),
            workerId = worker.id,
            workerName = workerName,
            workerBrief = worker.brief,
        )
        val deferred = CompletableDeferred<TaskCancelDecision>()
        val previous = synchronized(lock) {
            val prior = active
            active = Active(request, deferred)
            _pending.value = request
            prior
        }
        previous?.deferred?.cancel()
        return try {
            deferred.await()
        } finally {
            synchronized(lock) {
                if (active?.request?.id == request.id) {
                    active = null
                    _pending.value = null
                }
            }
        }
    }

    fun confirm(requestId: String): Boolean = resolve(requestId, TaskCancelDecision.CONFIRMED)

    fun decline(requestId: String): Boolean = resolve(requestId, TaskCancelDecision.DECLINED)

    private fun resolve(requestId: String, decision: TaskCancelDecision): Boolean {
        val deferred = synchronized(lock) {
            active?.takeIf { it.request.id == requestId }?.deferred
        } ?: return false
        return deferred.complete(decision)
    }

    /** Cancels any pending request (used when the encrypted session/container closes). */
    fun clear() {
        val previous = synchronized(lock) {
            val old = active
            active = null
            _pending.value = null
            old
        }
        previous?.deferred?.cancel()
    }
}
