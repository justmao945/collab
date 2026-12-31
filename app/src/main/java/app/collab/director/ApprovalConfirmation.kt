package app.collab.director

import app.collab.model.ACTIVE_WORKER_STATUSES
import java.util.UUID
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/** Request shown in the app-level confirmation dialog before creating a worker or schedule. */
data class PendingApprovalRequest(
    val id: String,
    val kind: String,
    val projectId: String = "",
    val tier: String = "",
    val executor: String = "",
    val brief: String = "",
    val scheduleName: String = "",
    val scheduleCadence: String = "",
) {
    val isSchedule: Boolean get() = kind == KIND_SCHEDULE

    companion object {
        const val KIND_TASK = "task"
        const val KIND_SCHEDULE = "schedule"
    }
}

enum class ApprovalDecision { APPROVED, DECLINED }

interface ApprovalConfirmation {
    suspend fun request(request: PendingApprovalRequest): ApprovalDecision
}

/** Fail-closed default for tool unit tests without a UI bridge: never approves. */
object DeclineApprovalConfirmation : ApprovalConfirmation {
    override suspend fun request(request: PendingApprovalRequest): ApprovalDecision =
        ApprovalDecision.DECLINED
}

/** Modeled on NodeSelectionConfirmationCoordinator: one pending request answered through UI state. */
class ApprovalConfirmationCoordinator : ApprovalConfirmation {
    private class Active(
        val request: PendingApprovalRequest,
        val deferred: CompletableDeferred<ApprovalDecision>,
    )

    private val lock = Any()
    private var active: Active? = null
    private val _pending = MutableStateFlow<PendingApprovalRequest?>(null)
    val pending: StateFlow<PendingApprovalRequest?> = _pending.asStateFlow()

    override suspend fun request(request: PendingApprovalRequest): ApprovalDecision {
        val deferred = CompletableDeferred<ApprovalDecision>()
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

    fun approve(requestId: String): Boolean = resolve(requestId, ApprovalDecision.APPROVED)

    fun decline(requestId: String): Boolean = resolve(requestId, ApprovalDecision.DECLINED)

    private fun resolve(requestId: String, decision: ApprovalDecision): Boolean {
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

/**
 * Per-chat delegation gate: confirms the first task create for each project+tier in a trigger
 * (unless auto-approve is on), remembers confirmed project+tier pairs for that trigger, and
 * deduplicates identical active briefs created by this chat session.
 */
internal class DirectorTaskGate(
    private val autoApprove: suspend () -> Boolean,
    private val confirmation: ApprovalConfirmation,
) {
    private val lock = Any()
    private val passedTriggers = HashMap<String, MutableSet<String>>()
    private val briefWorkers = HashMap<String, String>()

    suspend fun confirmTask(
        assistantLocalId: String,
        projectId: String,
        tier: String,
        executor: String,
        brief: String,
    ): Boolean {
        if (autoApprove()) return true
        val trigger = triggerKey(assistantLocalId)
        val pairKey = "$projectId|$tier"
        val alreadyPassed = synchronized(lock) {
            passedTriggers[trigger]?.contains(pairKey) == true
        }
        if (alreadyPassed) return true
        val decision = confirmation.request(
            PendingApprovalRequest(
                id = UUID.randomUUID().toString(),
                kind = PendingApprovalRequest.KIND_TASK,
                projectId = projectId,
                tier = tier,
                executor = executor,
                brief = brief.take(MAX_DIALOG_BRIEF_CHARS),
            ),
        )
        if (decision != ApprovalDecision.APPROVED) return false
        synchronized(lock) {
            passedTriggers.getOrPut(trigger) { mutableSetOf() }.add(pairKey)
        }
        return true
    }

    suspend fun confirmSchedule(name: String, cadence: String, prompt: String): Boolean {
        if (autoApprove()) return true
        val decision = confirmation.request(
            PendingApprovalRequest(
                id = UUID.randomUUID().toString(),
                kind = PendingApprovalRequest.KIND_SCHEDULE,
                scheduleName = name,
                scheduleCadence = cadence,
                brief = prompt.take(MAX_DIALOG_BRIEF_CHARS),
            ),
        )
        return decision == ApprovalDecision.APPROVED
    }

    /** Returns an existing active worker id for the identical project+tier+brief, else null. */
    fun activeDuplicate(
        projectId: String,
        tier: String,
        brief: String,
        statusOf: (String) -> String?,
    ): String? {
        val key = briefKey(projectId, tier, brief)
        val id = synchronized(lock) { briefWorkers[key] } ?: return null
        val status = statusOf(id)
        if (status != null && status in ACTIVE_WORKER_STATUSES) return id
        synchronized(lock) { if (briefWorkers[key] == id) briefWorkers.remove(key) }
        return null
    }

    fun rememberWorker(projectId: String, tier: String, brief: String, workerId: String) {
        if (workerId.isBlank()) return
        synchronized(lock) {
            briefWorkers[briefKey(projectId, tier, brief)] = workerId
        }
    }

    private fun briefKey(projectId: String, tier: String, brief: String): String =
        "$projectId|$tier|${brief.trim()}"

    private fun triggerKey(assistantLocalId: String): String {
        val match = ROUND_SUFFIX.matchEntire(assistantLocalId) ?: return assistantLocalId
        return match.groupValues[1]
    }

    companion object {
        const val MAX_DIALOG_BRIEF_CHARS = 500
        private val ROUND_SUFFIX = Regex("^(.+):\\d+$")
    }
}
