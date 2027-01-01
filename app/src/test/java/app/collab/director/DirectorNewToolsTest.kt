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
import app.collab.model.ModelMessage
import app.collab.model.ModelToolCall
import app.collab.model.PairedNode
import app.collab.model.ProjectInfo
import app.collab.model.ProjectSearchMatch
import app.collab.model.ProjectSearchResult
import app.collab.model.TokenUsage
import app.collab.model.WorkerResult
import app.collab.model.WorkerSummary
import app.collab.model.WorkerTestEvidence
import app.collab.net.NodeJson
import app.collab.net.WorkerPage
import app.collab.storage.JvmAesGcmCipher
import app.collab.storage.SecretBox
import app.collab.testLanEndpoint
import javax.crypto.KeyGenerator
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

class DirectorNewToolsTest {
    private lateinit var nodeData: FakeNodeDataStore
    private lateinit var gateway: FakeNodeGateway
    private lateinit var settings: SettingsStore
    private lateinit var tools: DirectorTools

    @Before
    fun setUp() {
        settings = SettingsStore(
            FakeSettingsDao(),
            SecretBox(JvmAesGcmCipher(KeyGenerator.getInstance("AES").apply { init(256) }.generateKey())),
        )
        nodeData = FakeNodeDataStore(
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
        nodeData.catalog.replace(
            "node-1",
            listOf(ProjectInfo("p1", "App", "/work", 0)),
            fakeNodeAgents(),
        )
        gateway = FakeNodeGateway()
        tools = DirectorTools(
            todos = TodoStore(FakeTodoDao()) { 1_000L },
            settings = settings,
            memory = testMemoryStore(settings, { 1_000L }),
            cache = nodeData,
            workers = WorkerSummaryStore(),
            gateway = gateway,
            directorGateway = FakeKimiGateway(),
            chat = ChatStore(FakeTimelineDao(), FakePendingPromptDao(), FakeTriggerDao(), InlineTestRunner) { 1_000L },
            clock = { 1_000L },
        )
    }

    @Test
    fun taskListFiltersByProjectAndStatusAndReportsTruncation() = runBlocking {
        val running1 = worker("w1", "p1", "running")
        val idle1 = worker("w2", "p1", "idle")
        val running2 = worker("w3", "p1", "running")
        val otherProject = worker("w4", "p2", "running")
        gateway.workerPages = listOf(
            WorkerPage(listOf(running1, idle1), "1"),
            WorkerPage(listOf(running2, otherProject), ""),
        )
        val filtered = parse(
            tools.execute(
                ModelToolCall(
                    "1",
                    "task",
                    """{"action":"list","projectId":"p1","status":"running","limit":5}""",
                ),
                "assistant:1",
            ),
        )
        val ids = filtered["workers"]!!.jsonArray.map { it.jsonObject["id"]!!.jsonPrimitive.content }
        assertEquals(listOf("w1", "w3"), ids)
        assertEquals("2", filtered["count"]!!.jsonPrimitive.content)
        assertFalse(filtered["truncated"]!!.jsonPrimitive.content.toBoolean())

        val truncated = parse(
            tools.execute(
                ModelToolCall("2", "task", """{"action":"list","projectId":"p1","limit":1}"""),
                "assistant:1",
            ),
        )
        assertEquals(
            listOf("w1"),
            truncated["workers"]!!.jsonArray.map { it.jsonObject["id"]!!.jsonPrimitive.content },
        )
        assertTrue(truncated["truncated"]!!.jsonPrimitive.content.toBoolean())
    }

    @Test
    fun projectGrepAndGlobUseNewSearchRouteWithBoundedResults() = runBlocking {
        gateway.projectGrepResult = ProjectSearchResult(
            matches = listOf(ProjectSearchMatch(path = "src/A.kt", line = 3, column = 2, preview = "val answer = 42")),
            truncated = true,
        )
        val grepRaw = tools.execute(
            ModelToolCall(
                "g1",
                "project",
                """{"action":"grep","projectId":"p1","query":"answer","glob":"*.kt","maxResults":10}""",
            ),
            "assistant:1",
        )
        val grep = parse(grepRaw)
        assertTrue(grep["truncated"]!!.jsonPrimitive.content.toBoolean())
        val match = grep["matches"]!!.jsonArray.single().jsonObject
        assertEquals("src/A.kt", match["path"]!!.jsonPrimitive.content)
        assertEquals("3", match["line"]!!.jsonPrimitive.content)
        assertEquals("val answer = 42", match["preview"]!!.jsonPrimitive.content)
        val grepRequest = gateway.projectGrepCalls.single()
        assertEquals("p1", grepRequest.projectId)
        assertEquals("answer", grepRequest.query)
        assertEquals("*.kt", grepRequest.glob)
        assertEquals(10, grepRequest.maxResults)

        gateway.projectGlobResult = ProjectSearchResult(
            matches = listOf(ProjectSearchMatch(path = "src/B.kt")),
            truncated = false,
        )
        val glob = parse(
            tools.execute(
                ModelToolCall(
                    "g2",
                    "project",
                    """{"action":"glob","projectId":"p1","pattern":"**/*.kt"}""",
                ),
                "assistant:1",
            ),
        )
        assertEquals("src/B.kt", glob["matches"]!!.jsonArray.single().jsonObject["path"]!!.jsonPrimitive.content)
        val globRequest = gateway.projectGlobCalls.single()
        assertEquals("**/*.kt", globRequest.pattern)
        assertEquals(50, globRequest.maxResults)
    }

    @Test
    fun workerDoneTextIncludesResultDigestAndFallsBackOn404() = runBlocking {
        val digest = WorkerResult(
            requestId = "req-1",
            workerId = "w-done",
            status = "idle",
            result = "All tests passed and the feature is complete.",
            changedPaths = listOf("src/A.kt", "src/B.kt"),
            testEvidence = WorkerTestEvidence(count = 3),
            finishedAt = 2_000L,
        )
        gateway.workerResults["w-done"] = digest
        gateway.workers = listOf(
            WorkerSummary(
                id = "w-done",
                projectId = "p1",
                profileId = "small",
                status = "idle",
                createdAt = 1_000L,
                updatedAt = 2_000L,
            ),
        )
        val withDigest = tools.workerDoneMessage("w-done")
        assertTrue(withDigest.startsWith("Worker completion event for w-done."))
        assertTrue(withDigest.contains("Terminal result digest"))
        assertTrue(withDigest.contains("All tests passed and the feature is complete."))
        assertTrue(withDigest.contains("src/A.kt"))
        assertTrue(withDigest.contains("\"count\":3"))
        assertEquals("node-1" to "w-done", gateway.workerResultCalls.single())

        val fallback = tools.workerDoneMessage("w-missing")
        assertTrue(fallback.startsWith("Worker completion event for w-missing."))
        assertFalse("404 falls back to stats-only text", fallback.contains("Terminal result digest"))
        assertTrue(fallback.contains("task action status"))
    }

    @Test
    fun workerCompletionTriggerCarriesDigestInContextButNeverInVisibleTimeline() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            settings.saveApiKey("key")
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
            gateway.workers = listOf(worker)
            gateway.workerResults["w-done"] = WorkerResult(
                workerId = "w-done",
                status = "idle",
                result = "SECRET_RESULT_BODY",
                changedPaths = listOf("a.kt"),
                testEvidence = WorkerTestEvidence(count = 1),
                finishedAt = 2_000L,
            )
            val kimi = MutableScriptKimiGateway().apply {
                script = listOf(finalCompletion("Worker finished."))
            }
            val pendingDao = FakePendingPromptDao()
            val chat = ChatStore(FakeTimelineDao(), pendingDao, FakeTriggerDao(), InlineTestRunner) { 1_000L }
            val engineTools = DirectorTools(
                todos = TodoStore(FakeTodoDao()) { 1_000L },
                settings = settings,
                memory = testMemoryStore(settings, { 1_000L }),
                cache = nodeData,
                workers = WorkerSummaryStore(),
                gateway = gateway,
                directorGateway = kimi,
                chat = chat,
                clock = { 1_000L },
            )
            val context = ContextStore(EngineFakeContextDao(), InlineTestRunner) { 1_000L }
            val engine = DirectorEngine(
                scope = scope,
                chat = chat,
                contextStore = context,
                settings = settings,
                tools = engineTools,
                gateway = kimi,
                clock = { 1_000L },
            )
            engine.onWorkerCompletion(worker)
            withTimeout(5_000) {
                while (engine.state.value.running || engine.state.value.pendingTriggers > 0) delay(10)
            }
            val userMessage = kimi.requests.single().second
                .first { it.jsonObject["role"]?.jsonPrimitive?.content == "user" }
            val content = userMessage.jsonObject["content"]!!.jsonPrimitive.content
            assertTrue("digest reaches the model context", content.contains("SECRET_RESULT_BODY"))
            assertTrue(content.contains("a.kt"))
            val persisted = context.load().messages.joinToString("\n") { it.content.orEmpty() }
            assertTrue(
                "result digest must never be persisted to Room context",
                !persisted.contains("SECRET_RESULT_BODY"),
            )
            val timeline = chat.timeline()
            assertTrue(
                "worker output must never be persisted to the visible timeline",
                timeline.none { it.content.contains("SECRET_RESULT_BODY") },
            )
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun compactionKeepsLatestTaskStatusWaitAndListResultsIntact() = runBlocking {
        val groups = listOf(
            toolExchange("0", "task", "OLD_STATUS" + "a".repeat(2000), """{"action":"status"}"""),
            toolExchange("1", "task", "NEW_STATUS", """{"action":"status"}"""),
            toolExchange("2", "task", "WAIT_NEW", """{"action":"wait"}"""),
            toolExchange("3", "task", "LIST_NEW", """{"action":"list"}"""),
            toolExchange("4", "project", "PROJECT_OLD" + "b".repeat(1200), """{"action":"list"}"""),
            toolExchange("5", "todo", "x".repeat(1600), """{"action":"list"}"""),
        )
        val messages = listOf(ModelMessage(localId = "u", role = "user", content = "start")) +
            groups.flatten()
        val lastGroupTokens = ContextCompactor.estimateTokens(groups.last())
        val threshold = (lastGroupTokens + 50) * 2
        val result = ContextCompactor.compact(messages, threshold)
        assertTrue("compaction must change the context", result.changed)
        val byLocalId = result.messages.associateBy { it.localId }
        assertEquals("OLD_STATUS".let { ContextCompactor.SHAKEN_TOOL_RESULT }, byLocalId["t0"]!!.content)
        assertEquals("NEW_STATUS", byLocalId["t1"]!!.content)
        assertEquals("WAIT_NEW", byLocalId["t2"]!!.content)
        assertEquals("LIST_NEW", byLocalId["t3"]!!.content)
        assertEquals(ContextCompactor.SHAKEN_TOOL_RESULT, byLocalId["t4"]!!.content)
    }

    private fun toolExchange(
        index: String,
        toolName: String,
        content: String,
        arguments: String = "{}",
    ): List<ModelMessage> {
        val callId = "c$index"
        return listOf(
            ModelMessage(
                localId = "a$index",
                role = "assistant",
                content = null,
                toolCalls = listOf(ModelToolCall(callId, toolName, arguments)),
            ),
            ModelMessage(
                localId = "t$index",
                role = "tool",
                content = content,
                toolCallId = callId,
                name = toolName,
            ),
        )
    }

    private fun worker(id: String, projectId: String, status: String) = WorkerSummary(
        id = id,
        name = id,
        projectId = projectId,
        profileId = "small",
        status = status,
        createdAt = 1_000L,
        updatedAt = 1_000L,
    )

    private fun finalCompletion(content: String) = ModelCompletion(
        content = content,
        reasoning = null,
        toolCalls = emptyList(),
        usage = TokenUsage(promptTokens = 50, completionTokens = 5, totalTokens = 55),
        finishReason = "stop",
    )

    private fun parse(raw: String): JsonObject = NodeJson.parseToJsonElement(raw) as JsonObject
}
