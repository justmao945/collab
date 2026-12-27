package app.collab.director

import app.collab.model.WorkerSummary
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
)

enum class TaskCancelDecision { CONFIRMED, DECLINED }

interface TaskCancelConfirmation {
    suspend fun request(worker: WorkerSummary): TaskCancelDecision
}

/** Fail-closed default for tool unit tests or any wiring without a UI bridge: never aborts. */
object DeclineTaskCancelConfirmation : TaskCancelConfirmation {
    override suspend fun request(worker: WorkerSummary): TaskCancelDecision =
        TaskCancelDecision.DECLINED
}

class TaskCancelConfirmationCoordinator : TaskCancelConfirmation {
    private class Active(
        val request: PendingTaskCancelRequest,
        val deferred: CompletableDeferred<TaskCancelDecision>,
    )

    private val lock = Any()
    private var active: Active? = null
    private val _pending = MutableStateFlow<PendingTaskCancelRequest?>(null)
    val pending: StateFlow<PendingTaskCancelRequest?> = _pending.asStateFlow()

    override suspend fun request(worker: WorkerSummary): TaskCancelDecision {
        val workerName = worker.name.takeIf { it.isNotBlank() } ?: worker.id
        val request = PendingTaskCancelRequest(
            id = UUID.randomUUID().toString(),
            workerId = worker.id,
            workerName = workerName,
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
