package app.collab.data

import app.collab.db.DirectorTriggerDao
import app.collab.db.DirectorTriggerEntity
import app.collab.db.PendingPromptDao
import app.collab.db.PendingPromptEntity
import app.collab.db.TimelineDao
import app.collab.db.TimelineMessageEntity
import app.collab.db.TransactionRunner
import app.collab.model.WorkerSnapshot
import java.util.UUID
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first

/**
 * Visible endless timeline, pending prompts and persisted worker-completion trigger dedupe.
 * Visible history is intentionally separate from the canonical Director model context.
 */
class ChatStore(
    private val timelineDao: TimelineDao,
    private val pendingPromptDao: PendingPromptDao,
    private val triggerDao: DirectorTriggerDao,
    private val transactions: TransactionRunner,
    private val clock: () -> Long = System::currentTimeMillis,
) {
    fun observeTimeline(): Flow<List<TimelineMessageEntity>> = timelineDao.observeAll()

    fun observeUnconsumedTriggers(): Flow<Int> = triggerDao.observeUnconsumedCount()

    suspend fun timeline(): List<TimelineMessageEntity> = timelineDao.observeAll().first()

    suspend fun getMessage(id: String): TimelineMessageEntity? = timelineDao.getById(id)

    suspend fun appendUserPrompt(promptId: String, text: String) {
        val now = clock()
        transactions.run {
            timelineDao.upsert(
                TimelineMessageEntity(
                    id = promptId,
                    role = ROLE_USER,
                    content = text,
                    createdAt = now,
                    status = STATUS_COMPLETE,
                    kind = KIND_CHAT,
                ),
            )
            pendingPromptDao.upsert(
                PendingPromptEntity(
                    id = promptId,
                    text = text,
                    createdAt = now,
                    status = PROMPT_PENDING,
                ),
            )
        }
    }

    suspend fun upsertAssistantMessage(
        id: String,
        content: String,
        status: String = STATUS_COMPLETE,
        reasoning: String? = null,
        createdAt: Long = clock(),
    ) {
        timelineDao.upsert(
            TimelineMessageEntity(
                id = id,
                role = ROLE_ASSISTANT,
                content = content,
                createdAt = createdAt,
                status = status,
                kind = KIND_CHAT,
                reasoning = reasoning,
            ),
        )
    }

    suspend fun updateMessageStatus(id: String, status: String, content: String? = null) {
        val existing = timelineDao.getById(id) ?: return
        timelineDao.upsert(
            existing.copy(
                status = status,
                content = content ?: existing.content,
            ),
        )
    }

    suspend fun deleteMessage(id: String) = timelineDao.deleteById(id)

    /**
     * Upserts one quiet task card for a delegated worker. The card keeps the worker's creation
     * time so timeline order stays stable; live fields are refreshed from the worker cache in UI.
     */
    suspend fun upsertWorkerCard(worker: WorkerSnapshot) {
        val id = workerCardId(worker.id)
        val existing = timelineDao.getById(id)
        val createdAt = existing?.createdAt ?: worker.createdAt.takeIf { it > 0 } ?: clock()
        val title = worker.name.takeIf { it.isNotBlank() }
            ?: worker.brief.lineSequence().firstOrNull()?.take(80)?.takeIf { it.isNotBlank() }
            ?: worker.id
        timelineDao.upsert(
            TimelineMessageEntity(
                id = id,
                role = ROLE_TASK,
                content = worker.brief,
                createdAt = createdAt,
                status = worker.status,
                kind = KIND_TASK,
                refId = worker.id,
                title = title,
            ),
        )
    }

    suspend fun listActivePrompts(): List<PendingPromptEntity> = pendingPromptDao.getActive()

    suspend fun markPromptRunning(id: String) = pendingPromptDao.updateStatus(id, PROMPT_RUNNING)

    suspend fun markPromptDone(id: String) = pendingPromptDao.updateStatus(id, PROMPT_DONE)

    suspend fun markPromptCancelled(id: String) = pendingPromptDao.updateStatus(id, PROMPT_CANCELLED)

    suspend fun resetRunningPromptsToPending() = pendingPromptDao.markRunningPending()

    suspend fun getPrompt(id: String): PendingPromptEntity? = pendingPromptDao.getById(id)

    /** Returns true only for the first caller that records this completion key. */
    suspend fun recordDirectorTrigger(key: String, workerId: String, payloadJson: String): Boolean {
        val rowId = triggerDao.insertIgnore(
            DirectorTriggerEntity(
                key = key,
                workerId = workerId,
                payloadJson = payloadJson,
                createdAt = clock(),
            ),
        )
        return rowId != -1L
    }

    suspend fun listUnconsumedTriggers(): List<DirectorTriggerEntity> = triggerDao.listUnconsumed()

    suspend fun markTriggerConsumed(key: String) = triggerDao.markConsumed(key, clock())

    companion object {
        const val ROLE_USER = "user"
        const val ROLE_ASSISTANT = "assistant"
        const val ROLE_TASK = "task"

        const val KIND_CHAT = "chat"
        const val KIND_TASK = "task"

        const val STATUS_COMPLETE = "complete"
        const val STATUS_STREAMING = "streaming"
        const val STATUS_ERROR = "error"
        const val STATUS_ERROR_NO_KEY = "error_no_key"
        const val STATUS_STOPPED = "stopped"

        const val PROMPT_PENDING = "pending"
        const val PROMPT_RUNNING = "running"
        const val PROMPT_DONE = "done"
        const val PROMPT_CANCELLED = "cancelled"

        fun workerCardId(workerId: String): String = "worker:$workerId"

        fun newPromptId(): String = UUID.randomUUID().toString()
    }
}
