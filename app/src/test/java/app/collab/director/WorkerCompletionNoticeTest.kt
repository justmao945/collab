package app.collab.director

import app.collab.FakeContextStoreDao
import app.collab.FakeNodeDataStore
import app.collab.FakeNodeGateway
import app.collab.FakePendingPromptDao
import app.collab.FakeSettingsDao
import app.collab.FakeTimelineDao
import app.collab.FakeTodoDao
import app.collab.FakeTriggerDao
import app.collab.InlineTestRunner
import app.collab.data.ChatStore
import app.collab.data.ContextStore
import app.collab.data.SettingsStore
import app.collab.data.TodoStore
import app.collab.data.WorkerSummaryStore
import app.collab.model.ModelCompletion
import app.collab.model.ModelDelta
import app.collab.model.TokenUsage
import app.collab.model.ToolSpec
import app.collab.model.WorkerSummary
import app.collab.net.DirectorGateway
import app.collab.storage.JvmAesGcmCipher
import app.collab.storage.SecretBox
import java.util.concurrent.atomic.AtomicLong
import javax.crypto.KeyGenerator
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.JsonArray
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * An accepted worker completion shows exactly one persisted, name-only notice row, ordered before
 * the Director's later summary, and repeated sync deliveries or recovery never add another.
 */
class WorkerCompletionNoticeTest {
    @Test
    fun acceptedCompletionPersistsOneNoticeBeforeTheDirectorSummary() = runBlocking {
        val harness = NoticeHarness()
        try {
            val kimi = NoticeDirectorGateway("Builder finished the release checklist.")
            val engine = harness.engine(kimi)
            val worker = worker()

            engine.onWorkerCompletion(worker)
            awaitIdle(engine)
            // Same completion identity replayed with different mutable fields is not a new notice.
            engine.onWorkerCompletion(
                worker.copy(updatedAt = 2_500, error = "Changed error"),
            )
            engine.onWorkerCompletion(worker)
            awaitIdle(engine)

            val timeline = harness.chat.timeline()
            val notices = timeline.filter { it.role == ChatStore.ROLE_EVENT }
            assertEquals("exactly one visible notice per completion", 1, notices.size)
            val notice = notices.single()
            assertEquals(ChatStore.KIND_WORKER_EVENT, notice.kind)
            assertEquals("Builder", notice.content)
            assertEquals("w-complete", notice.refId)
            assertEquals(ChatStore.STATUS_COMPLETE, notice.status)
            assertTrue(notice.id.startsWith("ack:"))
            // Only the display name is visible: the raw completion payload never reaches the row.
            assertFalse(notice.content.contains("{"))
            assertFalse(notice.content.contains("counts"))
            assertNull(notice.title)

            val summaries = timeline.filter { it.role == ChatStore.ROLE_ASSISTANT }
            assertEquals(1, summaries.size)
            assertEquals("Builder finished the release checklist.", summaries.single().content)
            // Timeline order is the persisted (createdAt, id) order: notice, then summary.
            assertEquals(listOf(notice.id, summaries.single().id), timeline.map { it.id })
            assertEquals(
                "stored order must render the notice before the summary",
                listOf(notice.id, summaries.single().id),
                timeline.sortedWith(compareBy({ it.createdAt }, { it.id })).map { it.id },
            )
            assertTrue(
                "notice must precede the summary even at the same creation millisecond",
                notice.createdAt <= summaries.single().createdAt,
            )
            assertEquals(1, kimi.requests)
        } finally {
            harness.close()
        }
    }

    @Test
    fun recoveryAndRestartDoNotInsertDuplicateNotices() = runBlocking {
        val harness = NoticeHarness()
        try {
            val kimi = NoticeDirectorGateway("Summary after recovery.")
            val engine = harness.engine(kimi)
            engine.onWorkerCompletion(worker())
            awaitIdle(engine)
            assertEquals(1, harness.chat.timeline().count { it.role == ChatStore.ROLE_EVENT })

            // Process restart: a fresh Director over the same stores replays recovery and the same
            // completion identity. Neither may add a second notice.
            val restarted = harness.engine(NoticeDirectorGateway("Second summary."))
            restarted.startRecovery()
            delay(100)
            restarted.onWorkerCompletion(worker())
            awaitIdle(restarted)
            restarted.onWorkerCompletion(worker().copy(turn = 0, status = "idle", updatedAt = 9_000))
            awaitIdle(restarted)

            val notices = harness.chat.timeline().filter { it.role == ChatStore.ROLE_EVENT }
            assertEquals(1, notices.size)
            assertEquals("Builder", notices.single().content)
            // One later terminal turn is a genuinely new completion and gets its own notice.
            restarted.onWorkerCompletion(worker().copy(turn = 1, updatedAt = 9_500))
            awaitIdle(restarted)
            assertEquals(2, harness.chat.timeline().count { it.role == ChatStore.ROLE_EVENT })
        } finally {
            harness.close()
        }
    }
}

private fun worker(): WorkerSummary = WorkerSummary(
    id = "w-complete",
    projectId = "p1",
    profileId = "prof-1",
    name = "Builder",
    status = "idle",
    turn = 0,
    createdAt = 1_000,
    updatedAt = 2_000,
    counts = app.collab.model.WorkerCounts(changedFiles = 2, testEvidence = 1),
)

private suspend fun awaitIdle(engine: DirectorEngine) {
    withTimeout(10_000) {
        while (engine.state.value.active) delay(5)
    }
    delay(50)
}

private class NoticeDirectorGateway(private val answer: String) : DirectorGateway {
    var requests: Int = 0
        private set

    override suspend fun streamChat(
        providerId: String,
        modelId: String,
        apiKey: String,
        sessionId: String,
        messages: JsonArray,
        tools: List<ToolSpec>,
        reasoningEffort: String,
        onDelta: (ModelDelta) -> Unit,
    ): ModelCompletion {
        maintenanceCompletion(messages)?.let { return it }
        requests++
        onDelta(ModelDelta(content = answer))
        return ModelCompletion(
            content = answer,
            reasoning = null,
            toolCalls = emptyList(),
            usage = TokenUsage(promptTokens = 60, completionTokens = 8, totalTokens = 68),
            finishReason = "stop",
        )
    }

    override suspend fun webSearch(
        providerId: String,
        apiKey: String,
        query: String,
        count: Int,
        needContent: Boolean,
    ): String = """{"search_results":[]}"""

    override suspend fun fetch(providerId: String, apiKey: String, url: String): String = """{"content":""}"""

    override suspend fun testApiKey(providerId: String, apiKey: String, sessionId: String) = Unit
}

/** Stores with a monotonic clock, so timeline order follows real acceptance order. */
private class NoticeHarness {
    val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val clock = AtomicLong(1_000)
    private val now: () -> Long = { clock.addAndGet(10) }
    private val pendingDao = FakePendingPromptDao()
    val chat = ChatStore(
        timelineDao = FakeTimelineDao(),
        pendingPromptDao = pendingDao,
        triggerDao = FakeTriggerDao(),
        transactions = InlineTestRunner,
        clock = now,
    )
    private val context = ContextStore(FakeContextStoreDao(), InlineTestRunner, clock = now)
    private val settings = SettingsStore(
        FakeSettingsDao(),
        SecretBox(JvmAesGcmCipher(KeyGenerator.getInstance("AES").apply { init(256) }.generateKey())),
    )

    init {
        runBlocking { settings.saveApiKey("director-test-key") }
    }

    fun engine(kimi: DirectorGateway): DirectorEngine {
        val tools = DirectorTools(
            todos = TodoStore(FakeTodoDao(), now),
            settings = settings,
            memory = testMemoryStore(settings, now),
            cache = FakeNodeDataStore(paired = null),
                workers = WorkerSummaryStore(),
            gateway = FakeNodeGateway(),
            directorGateway = kimi,
            chat = chat,
            clock = now,
        )
        return DirectorEngine(
            scope = scope,
            chat = chat,
            contextStore = context,
            settings = settings,
            tools = tools,
            gateway = kimi,
            clock = now,
        )
    }

    fun close() {
        scope.cancel()
    }
}
