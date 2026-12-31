package app.collab.director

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
import app.collab.data.SettingsStore
import app.collab.data.TodoStore
import app.collab.data.WorkerSummaryStore
import app.collab.fakeNodeAgents
import app.collab.model.ModelCompletion
import app.collab.model.ModelToolCall
import app.collab.model.PairedNode
import app.collab.model.ProjectInfo
import app.collab.model.TokenUsage
import app.collab.model.WorkerSummary
import app.collab.net.DirectorGateway
import app.collab.storage.JvmAesGcmCipher
import app.collab.storage.SecretBox
import app.collab.testLanEndpoint
import java.util.concurrent.atomic.AtomicInteger
import javax.crypto.KeyGenerator
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

class DirectorEnhancementFlowTest {
    @Test
    fun stopKeepsPartialStreamedOutputAndWritesStoppedRow() = runBlocking {
        val fixture = FlowFixture()
        try {
            val kimi = BlockingStreamKimiGateway("Partial streamed answer")
            val engine = fixture.engine(kimi)
            val promptId = ChatStore.newPromptId()
            fixture.chat.appendUserPrompt(promptId, "Write a long answer")
            engine.enqueuePrompt(promptId)
            withTimeout(5_000) { kimi.started.await() }
            withTimeout(5_000) {
                while (engine.state.value.streamingText != "Partial streamed answer") delay(5)
            }
            engine.interruptCurrent()
            withTimeout(5_000) {
                while (engine.state.value.running || engine.state.value.pendingTriggers > 0) delay(5)
            }
            val stopped = fixture.chat.timeline().firstOrNull { it.status == ChatStore.STATUS_STOPPED }
            assertNotNull("stop writes a stopped row", stopped)
            assertEquals("Partial streamed answer", stopped!!.content)
            assertEquals("stopped:assistant:$promptId:0", stopped.id)
            assertEquals(ChatStore.PROMPT_CANCELLED, fixture.pendingDao.getById(promptId)?.status)
            assertTrue(fixture.chat.timeline().any { it.role == ChatStore.ROLE_USER })
        } finally {
            fixture.close()
        }
    }

    @Test
    fun retryReEnqueuesSamePromptWithoutDuplicatingUserRow() = runBlocking {
        val fixture = FlowFixture()
        try {
            val kimi = FailThenAnswerKimiGateway("Recovered answer")
            val engine = fixture.engine(kimi)
            val promptId = ChatStore.newPromptId()
            fixture.chat.appendUserPrompt(promptId, "Please answer")
            engine.enqueuePrompt(promptId)
            withTimeout(5_000) {
                while (fixture.pendingDao.getById(promptId)?.status != ChatStore.PROMPT_DONE ||
                    engine.state.value.running
                ) {
                    delay(10)
                }
            }
            val errorRow = fixture.chat.getMessage("error:$promptId")
            assertNotNull(errorRow)
            assertEquals(ChatStore.STATUS_ERROR, errorRow!!.status)
            assertTrue(errorRow.content.contains("simulated outage"))

            assertTrue(fixture.chat.requeuePrompt(promptId))
            engine.enqueuePrompt(promptId)
            withTimeout(5_000) {
                while (fixture.pendingDao.getById(promptId)?.status != ChatStore.PROMPT_DONE ||
                    engine.state.value.running
                ) {
                    delay(10)
                }
            }
            val timeline = fixture.chat.timeline()
            assertEquals(1, timeline.count { it.role == ChatStore.ROLE_USER })
            assertTrue(timeline.any { it.role == ChatStore.ROLE_ASSISTANT && it.content == "Recovered answer" })
            assertEquals(2, kimi.requests.size)
        } finally {
            fixture.close()
        }
    }

    @Test
    fun identicalActiveBriefIsDeduplicatedUntilWorkerIsTerminal() = runBlocking {
        val fixture = FlowFixture(
            paired = PairedNode(
                nodeId = "node-1",
                nodeName = "Studio",
                key = TEST_CHANNEL_KEY,
                endpoints = listOf(testLanEndpoint("127.0.0.1", 7443)),
                deviceId = "device-1",
                token = "token-1",
                pairedAt = 1,
            ),
        )
        try {
            fixture.settings.setAutoApprove(true)
            fixture.nodeData.catalog.replace(
                "node-1",
                listOf(ProjectInfo("p1", "App", "/work", 0)),
                fakeNodeAgents(),
            )
            val ids = AtomicInteger()
            fixture.nodeGateway.createWorkerHandler = { request ->
                WorkerSummary(
                    id = "w-${ids.incrementAndGet()}",
                    name = "Worker",
                    projectId = request.projectId,
                    profileId = request.profileId,
                    status = "queued",
                    createdAt = 1_000L,
                    updatedAt = 1_000L,
                )
            }
            val workers = WorkerSummaryStore()
            val tools = fixture.tools(FakeKimiGateway(), workers)
            val args = """{"projectId":"p1","tier":"small","brief":"Implement the widget"}"""
            val first = parse(tools.execute(ModelToolCall("c1", "task", args), "assistant:prompt-1:0"))
            val second = parse(tools.execute(ModelToolCall("c2", "task", args), "assistant:prompt-1:1"))
            assertEquals("w-1", first["id"]!!.jsonPrimitive.content)
            assertEquals("w-1", second["id"]!!.jsonPrimitive.content)
            assertEquals("duplicate brief must not create a second worker", 1, fixture.nodeGateway.workerCreateRequests.size)

            workers.replaceAuthoritative(
                "node-1",
                listOf(
                    WorkerSummary(
                        id = "w-1",
                        projectId = "p1",
                        profileId = "small",
                        status = "idle",
                        createdAt = 1_000L,
                        updatedAt = 2_000L,
                    ),
                ),
            )
            val third = parse(
                tools.execute(ModelToolCall("c3", "task", args), "assistant:prompt-1:2"),
            )
            assertEquals("w-2", third["id"]!!.jsonPrimitive.content)
            assertEquals(2, fixture.nodeGateway.workerCreateRequests.size)
        } finally {
            fixture.close()
        }
    }

    @Test
    fun tokenBudgetExceededStopsTriggerWithBoundedErrorRow() = runBlocking {
        val fixture = FlowFixture()
        try {
            fixture.settings.setTokenBudget(50_000)
            val kimi = MutableScriptKimiGateway().apply {
                script = listOf(
                    ModelCompletion(
                        content = "An expensive answer.",
                        reasoning = null,
                        toolCalls = emptyList(),
                        usage = TokenUsage(promptTokens = 45_000, completionTokens = 10_000, totalTokens = 55_000),
                        finishReason = "stop",
                    ),
                )
            }
            val engine = fixture.engine(kimi)
            val promptId = ChatStore.newPromptId()
            fixture.chat.appendUserPrompt(promptId, "Do expensive work")
            engine.enqueuePrompt(promptId)
            withTimeout(5_000) {
                while (fixture.pendingDao.getById(promptId)?.status != ChatStore.PROMPT_DONE ||
                    engine.state.value.running
                ) {
                    delay(10)
                }
            }
            val errorRow = fixture.chat.getMessage("error:$promptId")
            assertNotNull("budget exceed writes an error row", errorRow)
            assertEquals(ChatStore.STATUS_ERROR, errorRow!!.status)
            assertTrue(errorRow.content.contains("token budget exceeded"))
            assertTrue(errorRow.content.length <= 600)
            val timeline = fixture.chat.timeline()
            assertFalse(
                "budget-exceeded round must not persist the answer as complete",
                timeline.any { it.role == ChatStore.ROLE_ASSISTANT && it.content == "An expensive answer." },
            )
        } finally {
            fixture.close()
        }
    }

    private class FlowFixture(paired: PairedNode? = null) {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val settings = SettingsStore(
            FakeSettingsDao(),
            SecretBox(JvmAesGcmCipher(KeyGenerator.getInstance("AES").apply { init(256) }.generateKey())),
        )
        val nodeData = FakeNodeDataStore(paired = paired)
        val nodeGateway = FakeNodeGateway()
        val pendingDao = FakePendingPromptDao()
        val chat = ChatStore(FakeTimelineDao(), pendingDao, FakeTriggerDao(), InlineTestRunner) { 1_000L }
        val context = ContextStore(EngineFakeContextDao(), InlineTestRunner) { 1_000L }

        init {
            runBlocking { settings.saveApiKey("test-key") }
        }

        fun tools(
            kimi: DirectorGateway,
            workers: WorkerSummaryStore = WorkerSummaryStore(),
        ): DirectorTools = DirectorTools(
            todos = TodoStore(FakeTodoDao()) { 1_000L },
            settings = settings,
            cache = nodeData,
            workers = workers,
            gateway = nodeGateway,
            directorGateway = kimi,
            chat = chat,
            clock = { 1_000L },
        )

        fun engine(kimi: DirectorGateway, tools: DirectorTools = tools(kimi)): DirectorEngine =
            DirectorEngine(
                scope = scope,
                chat = chat,
                contextStore = context,
                settings = settings,
                tools = tools,
                gateway = kimi,
                clock = { 1_000L },
            )

        fun close() {
            scope.cancel()
        }
    }

    private fun parse(raw: String): JsonObject = app.collab.net.NodeJson.parseToJsonElement(raw) as JsonObject
}
