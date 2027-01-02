package app.collab.data

import app.collab.InlineTestRunner
import app.collab.db.DirectorTriggerDao
import app.collab.db.DirectorTriggerEntity
import app.collab.db.PendingPromptDao
import app.collab.db.PendingPromptEntity
import app.collab.db.TimelineDao
import app.collab.db.TimelineMessageEntity
import app.collab.model.WorkerSummary
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Test

class ChatStoreWorkerCardTest {
    @Test
    fun slowerOlderCardUpsertCannotInterleaveWithNewerCardUpdate() = runBlocking {
        val dao = BlockingTimelineDao()
        val chat = ChatStore(
            timelineDao = dao,
            pendingPromptDao = NoopPendingPromptDao,
            triggerDao = NoopTriggerDao,
            transactions = InlineTestRunner,
            clock = { 100L },
        )
        val oldWorker = WorkerSummary(id = "w1", name = "Builder", status = "queued", createdAt = 10)
        val newWorker = oldWorker.copy(status = "idle", updatedAt = 2000)

        val first = launch { chat.upsertWorkerCard(oldWorker) }
        dao.firstReadStarted.await()
        val second = launch { chat.upsertWorkerCard(newWorker) }
        delay(50)
        assertEquals("second writer must wait for the card transaction", 1, dao.readCount)
        dao.releaseFirstRead.complete(Unit)
        first.join()
        second.join()

        val card = dao.getById(ChatStore.workerCardId("w1"))!!
        assertEquals("idle", card.status)
        assertEquals("card anchors to local insertion clock, not worker.createdAt", 100L, card.createdAt)
    }

    private class BlockingTimelineDao : TimelineDao {
        private val flow = MutableStateFlow<List<TimelineMessageEntity>>(emptyList())
        val firstReadStarted = CompletableDeferred<Unit>()
        val releaseFirstRead = CompletableDeferred<Unit>()
        var readCount = 0
            private set

        override fun observeAll(): Flow<List<TimelineMessageEntity>> = flow

        override suspend fun getById(id: String): TimelineMessageEntity? {
            val call = ++readCount
            if (call == 1) {
                firstReadStarted.complete(Unit)
                releaseFirstRead.await()
            }
            return flow.value.firstOrNull { it.id == id }
        }

        override suspend fun upsert(message: TimelineMessageEntity) {
            flow.value = flow.value.filterNot { it.id == message.id } + message
        }

        override suspend fun deleteById(id: String) {
            flow.value = flow.value.filterNot { it.id == id }
        }

        override suspend fun deleteAll() {
            flow.value = emptyList()
        }
    }

    private object NoopPendingPromptDao : PendingPromptDao {
        private val prompts = MutableStateFlow<List<PendingPromptEntity>>(emptyList())
        override suspend fun getAll(): List<PendingPromptEntity> = prompts.value
        override suspend fun getById(id: String): PendingPromptEntity? = prompts.value.firstOrNull { it.id == id }
        override suspend fun getActive(): List<PendingPromptEntity> = emptyList()
        override suspend fun upsert(prompt: PendingPromptEntity) = Unit
        override suspend fun updateStatus(id: String, status: String) = Unit
        override suspend fun markRunningPending() = Unit
    }

    private object NoopTriggerDao : DirectorTriggerDao {
        override suspend fun insertIgnore(trigger: DirectorTriggerEntity): Long = 1
        override suspend fun get(key: String): DirectorTriggerEntity? = null
        override suspend fun listUnconsumed(): List<DirectorTriggerEntity> = emptyList()
        override suspend fun markConsumed(key: String, at: Long) = Unit
        override fun observeUnconsumedCount(): Flow<Int> = MutableStateFlow(0)
    }
}
