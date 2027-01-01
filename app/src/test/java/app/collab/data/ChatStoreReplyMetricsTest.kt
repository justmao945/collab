package app.collab.data

import app.collab.InlineTestRunner
import app.collab.db.DirectorTriggerDao
import app.collab.db.DirectorTriggerEntity
import app.collab.db.PendingPromptDao
import app.collab.db.PendingPromptEntity
import app.collab.db.TimelineDao
import app.collab.db.TimelineMessageEntity
import app.collab.provider.ReplyMetrics
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Test

class ChatStoreReplyMetricsTest {
    @Test
    fun assistantMetricsPersistAndSurviveStatusOnlyUpdates() = runBlocking {
        val dao = FakeTimelineDao()
        val chat = ChatStore(
            timelineDao = dao,
            pendingPromptDao = NoopPendingPromptDao,
            triggerDao = NoopTriggerDao,
            transactions = InlineTestRunner,
            clock = { 100L },
        )
        val metrics = ReplyMetrics(
            durationMs = 3_400L,
            promptTokens = 1_000L,
            cachedTokens = 400L,
            completionTokens = 100L,
            costs = mapOf("CNY" to 0.01512),
        )

        chat.upsertAssistantMessage(
            id = "assistant:p:0",
            content = "answer",
            status = ChatStore.STATUS_COMPLETE,
            createdAt = 10L,
            replyMetrics = metrics,
        )
        val stored = dao.getById("assistant:p:0")!!.replyMetrics
        assertEquals(metrics, decode(stored))

        // A later status-only update must keep the stored metrics instead of erasing them.
        chat.upsertAssistantMessage(
            id = "assistant:p:0",
            content = "answer",
            status = ChatStore.STATUS_STOPPED,
            createdAt = 10L,
        )
        assertEquals(metrics, decode(dao.getById("assistant:p:0")!!.replyMetrics))

        val updated = metrics.copy(durationMs = 5_000L)
        chat.upsertAssistantMessage(
            id = "assistant:p:0",
            content = "answer",
            status = ChatStore.STATUS_COMPLETE,
            createdAt = 10L,
            replyMetrics = updated,
        )
        assertEquals(updated, decode(dao.getById("assistant:p:0")!!.replyMetrics))
    }

    private fun decode(raw: String?): ReplyMetrics? =
        raw?.let { app.collab.net.NodeJson.decodeFromString(ReplyMetrics.serializer(), it) }

    private class FakeTimelineDao : TimelineDao {
        private val flow = MutableStateFlow<List<TimelineMessageEntity>>(emptyList())
        override fun observeAll(): Flow<List<TimelineMessageEntity>> = flow
        override suspend fun getById(id: String): TimelineMessageEntity? =
            flow.value.firstOrNull { it.id == id }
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
        override suspend fun getAll(): List<PendingPromptEntity> = emptyList()
        override suspend fun getById(id: String): PendingPromptEntity? = null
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
