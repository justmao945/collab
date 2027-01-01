package app.collab.director

import app.collab.FakeMemoryDao
import app.collab.FakeNodeDataStore
import app.collab.FakeNodeGateway
import app.collab.FakePendingPromptDao
import app.collab.FakeSettingsDao
import app.collab.FakeTimelineDao
import app.collab.FakeTodoDao
import app.collab.FakeTriggerDao
import app.collab.InlineTestRunner
import app.collab.TEST_CHANNEL_KEY
import app.collab.data.ChatStore
import app.collab.data.ContextStore
import app.collab.data.MemoryStore
import app.collab.data.SettingsStore
import app.collab.data.TodoStore
import app.collab.data.WorkerSummaryStore
import app.collab.model.AgentSettings
import app.collab.model.ModelCompletion
import app.collab.model.ModelMessage
import app.collab.model.PairedNode
import app.collab.model.WorkerResult
import app.collab.model.WorkerSummary
import app.collab.model.WorkerTestEvidence
import app.collab.storage.JvmAesGcmCipher
import app.collab.storage.SecretBox
import app.collab.testLanEndpoint
import app.collab.testPairedNode
import javax.crypto.KeyGenerator
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class MemoryCompactionExtractionTest {
    @Test
    fun extractionRunsOncePerCompactionWithCompactedWindow() = runBlocking {
        val fixture = EngineFixture()
        try {
            fixture.gateway.replyFor = {
                """{"entries":[{"key":"compacted-fact","value":"Durable fact from old window","kind":"fact","importance":4,"confidence":0.9}]}"""
            }
            fixture.settings.saveAgentSettings(AgentSettings(contextThresholdPercent = 10))
            fixture.context.saveCheckpoint(
                messages = listOf(
                    ModelMessage(
                        localId = "old:user",
                        role = "user",
                        content = "OLD_CONTEXT marker " + "a".repeat(250_000),
                        createdAt = 1,
                    ),
                    ModelMessage(
                        localId = "old:assistant",
                        role = "assistant",
                        content = "OLD_ANSWER marker " + "b".repeat(250_000),
                        createdAt = 2,
                    ),
                    ModelMessage(localId = "recent:user", role = "user", content = "RECENT_KEEP marker", createdAt = 3),
                    ModelMessage(localId = "recent:assistant", role = "assistant", content = "recent answer", createdAt = 4),
                ),
                digest = null,
                lastPromptTokens = 0,
            )
            val engine = fixture.engine()
            val promptId = ChatStore.newPromptId()
            fixture.chat.appendUserPrompt(promptId, "Start a compacted turn")
            engine.enqueuePrompt(promptId)
            withTimeout(10_000) {
                while (fixture.tools.memory.snapshot().global.isEmpty()) delay(10)
            }
            val extraction = fixture.gateway.maintenanceCalls.single()
            assertEquals(MEMORY_EXTRACTION_MARKER, extraction.first.substringBefore("\n").trim())
            assertTrue(extraction.second.contains("OLD_CONTEXT marker"))
            assertTrue(extraction.second.contains("OLD_ANSWER marker"))
            assertFalse("kept suffix must not be sent", extraction.second.contains("RECENT_KEEP marker"))
            val saved = fixture.tools.memory.snapshot().global.single()
            assertEquals("compacted-fact", saved.key)
            assertEquals(MemoryStore.SOURCE_AUTO, saved.source)
        } finally {
            fixture.scope.cancel()
        }
    }

    @Test
    fun shakingOnlyCompactionDoesNotExtractMemoryOrCallSummarizer() = runBlocking {
        val fixture = EngineFixture()
        try {
            fixture.settings.saveAgentSettings(AgentSettings(contextThresholdPercent = 10))
            fixture.context.saveCheckpoint(
                messages = listOf(
                    ModelMessage(
                        localId = "old:assistant",
                        role = "assistant",
                        toolCalls = listOf(
                            app.collab.model.ModelToolCall("c1", "project", """{"action":"read"}"""),
                        ),
                        createdAt = 1,
                    ),
                    ModelMessage(
                        localId = "old:tool",
                        role = "tool",
                        content = "a".repeat(500_000),
                        toolCallId = "c1",
                        name = "project",
                        createdAt = 2,
                    ),
                    ModelMessage(localId = "recent:user", role = "user", content = "RECENT_KEEP", createdAt = 3),
                ),
                digest = null,
                lastPromptTokens = 0,
            )
            val engine = fixture.engine()
            val promptId = ChatStore.newPromptId()
            fixture.chat.appendUserPrompt(promptId, "Start a shaking-only turn")
            engine.enqueuePrompt(promptId)
            fixture.awaitIdle(engine)
            assertTrue(
                "shaking-only compaction must not trigger memory extraction",
                fixture.gateway.maintenanceCalls.isEmpty(),
            )
            assertTrue(fixture.tools.memory.snapshot().global.isEmpty())
            val loaded = fixture.context.load()
            assertTrue(loaded.messages.any { it.content == ContextCompactor.SHAKEN_TOOL_RESULT })
            assertTrue("shaking-only keeps every retained message", loaded.messages.size >= 3)
        } finally {
            fixture.scope.cancel()
        }
    }

    @Test
    fun noExtractionAfterNormalTurnOrWorkerCompletion() = runBlocking {
        val fixture = EngineFixture()
        try {
            val engine = fixture.engine()
            val promptId = ChatStore.newPromptId()
            fixture.chat.appendUserPrompt(promptId, "Remember that billing uses cents.")
            engine.enqueuePrompt(promptId)
            fixture.awaitIdle(engine)
            assertTrue("normal turn must not extract", fixture.gateway.maintenanceCalls.isEmpty())

            val worker = WorkerSummary(
                id = "w-done",
                name = "Builder",
                projectId = "p1",
                profileId = "small",
                status = "idle",
                turn = 2,
                createdAt = 1_000L,
                updatedAt = 2_000L,
            )
            fixture.nodeGateway.workers = listOf(worker)
            fixture.nodeGateway.workerResults["w-done"] = WorkerResult(
                workerId = "w-done",
                status = "idle",
                result = "WORKER_DIGEST_BODY fixed billing rounding",
                changedPaths = listOf("Billing.kt"),
                testEvidence = WorkerTestEvidence(count = 1),
                finishedAt = 2_000L,
            )
            engine.onWorkerCompletion(worker)
            fixture.awaitIdle(engine)
            assertTrue("worker completion must not extract", fixture.gateway.maintenanceCalls.isEmpty())
            assertTrue(fixture.tools.memory.snapshot().global.isEmpty())
        } finally {
            fixture.scope.cancel()
        }
    }

    private class EngineFixture {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val settings = SettingsStore(
            FakeSettingsDao(),
            SecretBox(JvmAesGcmCipher(KeyGenerator.getInstance("AES").apply { init(256) }.generateKey())),
        )
        val paired: PairedNode = testPairedNode(
            nodeId = "node-1",
            nodeName = "Studio",
            deviceId = "device-1",
            token = "token-1",
        ).copy(key = TEST_CHANNEL_KEY, endpoints = listOf(testLanEndpoint("127.0.0.1", 7443)))
        val nodeData = FakeNodeDataStore(paired = paired)
        val nodeGateway = FakeNodeGateway()
        val pendingDao = FakePendingPromptDao()
        val chat = ChatStore(FakeTimelineDao(), pendingDao, FakeTriggerDao(), InlineTestRunner) { 1_000L }
        val context = ContextStore(EngineFakeContextDao(), InlineTestRunner) { 1_000L }
        val gateway = TestCompactionMemoryGateway()

        init {
            runBlocking { settings.saveApiKey("test-key") }
        }

        val tools = DirectorTools(
            todos = TodoStore(FakeTodoDao()) { 1_000L },
            settings = settings,
            memory = MemoryStore(FakeMemoryDao(), settings, { 1_000L }),
            cache = nodeData,
            workers = WorkerSummaryStore(),
            gateway = nodeGateway,
            directorGateway = gateway,
            chat = chat,
            clock = { 1_000L },
        )

        fun engine(): DirectorEngine = DirectorEngine(
            scope = scope,
            chat = chat,
            contextStore = context,
            settings = settings,
            tools = tools,
            gateway = gateway,
            clock = { 1_000L },
        )

        suspend fun awaitIdle(engine: DirectorEngine) = withTimeout(5_000) {
            while (engine.state.value.running || engine.state.value.pendingTriggers > 0) delay(10)
        }
    }
}

private class TestCompactionMemoryGateway : app.collab.net.DirectorGateway {
    var replyFor: (String) -> String = { """{"entries":[]}""" }
    val maintenanceCalls = ArrayList<Pair<String, String>>()

    override suspend fun streamChat(
        providerId: String,
        modelId: String,
        apiKey: String,
        sessionId: String,
        messages: kotlinx.serialization.json.JsonArray,
        tools: List<app.collab.model.ToolSpec>,
        reasoningEffort: String,
        onDelta: (app.collab.model.ModelDelta) -> Unit,
    ): ModelCompletion {
        val system = ((messages.firstOrNull() as? kotlinx.serialization.json.JsonObject)
            ?.get("content") as? kotlinx.serialization.json.JsonPrimitive)?.content.orEmpty()
        val user = ((messages.getOrNull(1) as? kotlinx.serialization.json.JsonObject)
            ?.get("content") as? kotlinx.serialization.json.JsonPrimitive)?.content.orEmpty()
        if (system.contains(CONTEXT_SUMMARY_MARKER)) {
            return ModelCompletion(
                content = null,
                reasoning = null,
                toolCalls = emptyList(),
                usage = null,
                finishReason = "stop",
            )
        }
        if (system.contains(MEMORY_EXTRACTION_MARKER) ||
            system.contains(app.collab.schedule.MEMORY_CONSOLIDATION_SYSTEM_PROMPT)
        ) {
            maintenanceCalls += system to user
            return ModelCompletion(
                content = replyFor(system),
                reasoning = null,
                toolCalls = emptyList(),
                usage = null,
                finishReason = "stop",
            )
        }
        return ModelCompletion(
            content = "Done.",
            reasoning = null,
            toolCalls = emptyList(),
            usage = null,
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
