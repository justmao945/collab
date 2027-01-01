package app.collab.data

import app.collab.db.DirectorTriggerDao
import app.collab.db.DirectorTriggerEntity
import app.collab.db.PendingPromptDao
import app.collab.db.PendingPromptEntity
import app.collab.db.TimelineDao
import app.collab.db.TimelineMessageEntity
import app.collab.db.TransactionRunner
import app.collab.model.WorkerSummary
import app.collab.net.NodeJson
import app.collab.provider.ReplyMetrics
import java.util.UUID
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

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
    private val workerCardMutex = Mutex()

    fun observeTimeline(): Flow<List<TimelineMessageEntity>> = timelineDao.observeAll()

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

    /**
     * Persists one visible assistant row. Model reasoning stays in the encrypted Director context
     * and is never written to the visible timeline.
     */
    suspend fun upsertAssistantMessage(
        id: String,
        content: String,
        status: String = STATUS_COMPLETE,
        createdAt: Long = clock(),
        replyMetrics: ReplyMetrics? = null,
    ) {
        val existing = timelineDao.getById(id)
        val encodedMetrics = replyMetrics?.let {
            NodeJson.encodeToString(ReplyMetrics.serializer(), it)
        } ?: existing?.replyMetrics
        timelineDao.upsert(
            TimelineMessageEntity(
                id = id,
                role = ROLE_ASSISTANT,
                content = content,
                createdAt = createdAt,
                status = status,
                kind = KIND_CHAT,
                replyMetrics = encodedMetrics,
            ),
        )
    }

    /**
     * Upserts one quiet task card using only WorkerSummary fields. The card stores no brief or
     * output content; live status/activity/stats come from the in-memory summary in UI.
     */
    suspend fun upsertWorkerCard(worker: WorkerSummary) {
        // Preserve createdAt across concurrent card updates and serialize get-then-upsert so a
        // slower stale caller cannot overwrite a newer status/title for the same worker id.
        workerCardMutex.withLock {
            transactions.run {
                val id = workerCardId(worker.id)
                val existing = timelineDao.getById(id)
                val createdAt = existing?.createdAt ?: worker.createdAt.takeIf { it > 0 } ?: clock()
                val title = worker.name.takeIf { it.isNotBlank() } ?: worker.id
                val card = TimelineMessageEntity(
                    id = id,
                    role = ROLE_TASK,
                    content = "",
                    createdAt = createdAt,
                    status = worker.status,
                    kind = KIND_TASK,
                    refId = worker.id,
                    title = title,
                )
                if (existing != card) timelineDao.upsert(card)
            }
        }
    }

    suspend fun listActivePrompts(): List<PendingPromptEntity> = pendingPromptDao.getActive()

    /** Appends a scheduled-run user prompt with a schedule badge reference (kind = schedule). */
    suspend fun appendScheduledPrompt(
        promptId: String,
        text: String,
        scheduleId: String,
        scheduleName: String,
    ) {
        val now = clock()
        transactions.run {
            timelineDao.upsert(
                TimelineMessageEntity(
                    id = promptId,
                    role = ROLE_USER,
                    content = text,
                    createdAt = now,
                    status = STATUS_COMPLETE,
                    kind = KIND_SCHEDULE,
                    refId = scheduleId,
                    title = scheduleName,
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

    suspend fun scheduleIdForPrompt(promptId: String): String? {
        val row = timelineDao.getById(promptId) ?: return null
        if (row.kind != KIND_SCHEDULE) return null
        return row.refId?.takeIf { it.isNotBlank() }
    }

    /** Re-enqueues a finished/failed prompt without duplicating its visible user bubble. */
    suspend fun requeuePrompt(promptId: String): Boolean {
        val prompt = pendingPromptDao.getById(promptId) ?: return false
        if (prompt.status == PROMPT_PENDING || prompt.status == PROMPT_RUNNING) return false
        pendingPromptDao.updateStatus(promptId, PROMPT_PENDING)
        return true
    }

    suspend fun markPromptRunning(id: String) = pendingPromptDao.updateStatus(id, PROMPT_RUNNING)

    suspend fun markPromptDone(id: String) = pendingPromptDao.updateStatus(id, PROMPT_DONE)

    suspend fun markPromptCancelled(id: String) = pendingPromptDao.updateStatus(id, PROMPT_CANCELLED)

    suspend fun resetRunningPromptsToPending() = pendingPromptDao.markRunningPending()

    suspend fun getPrompt(id: String): PendingPromptEntity? = pendingPromptDao.getById(id)

    /**
     * Records the durable one-shot worker-completion trigger and, on first acceptance, the visible
     * "received worker completion" notice in the timeline.
     *
     * Dedupe is the trigger's own primary key (worker id + turn + terminal status), so repeated
     * sync deliveries, duplicate events and recovery replays never insert a second notice. Only
     * the worker's display name is stored: the raw completion payload stays in the internal
     * trigger row and is never shown. The notice id sorts before the Director's
     * `assistant:worker:...` summary id, so a same-millisecond acceptance still renders in order.
     */
    suspend fun recordWorkerCompletion(
        key: String,
        workerId: String,
        workerName: String,
        payloadJson: String,
    ): Boolean {
        val now = clock()
        var accepted = false
        transactions.run {
            accepted = triggerDao.insertIgnore(
                DirectorTriggerEntity(
                    key = key,
                    workerId = workerId,
                    payloadJson = payloadJson,
                    createdAt = now,
                ),
            ) != -1L
            if (accepted) {
                timelineDao.upsert(
                    TimelineMessageEntity(
                        id = workerNoticeId(key),
                        role = ROLE_EVENT,
                        content = workerName,
                        createdAt = now,
                        status = STATUS_COMPLETE,
                        kind = KIND_WORKER_EVENT,
                        refId = workerId,
                    ),
                )
            }
        }
        return accepted
    }

    suspend fun listUnconsumedTriggers(): List<DirectorTriggerEntity> = triggerDao.listUnconsumed()

    suspend fun markTriggerConsumed(key: String) = triggerDao.markConsumed(key, clock())

    companion object {
        const val ROLE_USER = "user"
        const val ROLE_ASSISTANT = "assistant"
        const val ROLE_TASK = "task"
        const val ROLE_EVENT = "event"

        const val KIND_CHAT = "chat"
        const val KIND_TASK = "task"
        const val KIND_WORKER_EVENT = "worker_event"
        const val KIND_SCHEDULE = "schedule"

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

        /** Sorts before `assistant:worker:...` for the same creation millisecond. */
        fun workerNoticeId(triggerKey: String): String = "ack:$triggerKey"

        fun newPromptId(): String = UUID.randomUUID().toString()
    }
}
