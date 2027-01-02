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
import app.collab.data.SettingsStore
import app.collab.data.TodoStore
import app.collab.data.WorkerSummaryStore
import app.collab.fakeClaudeAgent
import app.collab.fakeNodeAgents
import app.collab.model.ChildAgentExecutorIds
import app.collab.model.ChildAgentTier
import app.collab.model.ModelToolCall
import app.collab.model.NodeAgentItem
import app.collab.model.PairedNode
import app.collab.model.ProjectInfo
import app.collab.model.executorsFor
import app.collab.net.NodeJson
import app.collab.storage.JvmAesGcmCipher
import app.collab.storage.SecretBox
import app.collab.testLanEndpoint
import javax.crypto.KeyGenerator
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

class DirectorTierToolsTest {
    private lateinit var nodeData: FakeNodeDataStore
    private lateinit var gateway: FakeNodeGateway
    private lateinit var settings: SettingsStore
    private lateinit var workers: WorkerSummaryStore
    private lateinit var tools: DirectorTools

    @Before
    fun setUp() {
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
        gateway = FakeNodeGateway()
        settings = SettingsStore(
            FakeSettingsDao(),
            SecretBox(JvmAesGcmCipher(KeyGenerator.getInstance("AES").apply { init(256) }.generateKey())),
        )
        workers = WorkerSummaryStore()
        tools = DirectorTools(
            todos = TodoStore(FakeTodoDao(), clock = { 1000L }),
            settings = settings,
            memory = testMemoryStore(settings, { 1000L }),
            cache = nodeData,
            workers = workers,
            gateway = gateway,
            directorGateway = FakeKimiGateway(),
            chat = ChatStore(
                timelineDao = FakeTimelineDao(),
                pendingPromptDao = FakePendingPromptDao(),
                triggerDao = FakeTriggerDao(),
                transactions = InlineTestRunner,
                clock = { 1000L },
            ),
            clock = { 1000L },
        )
    }

    private suspend fun tool(name: String, args: String, callId: String = "call-$name") =
        tools.execute(ModelToolCall(id = callId, name = name, arguments = args), "assistant:1")

    private fun parse(raw: String): JsonObject = NodeJson.parseToJsonElement(raw) as JsonObject

    private fun errorCode(raw: String): String =
        parse(raw)["error"]!!.jsonObject["code"]!!.jsonPrimitive.content

    @Test
    fun taskUsesSingleSelectedExecutorProfileIdForEachTier() = runTest {
        nodeData.catalog.replace(
            "node-1",
            listOf(ProjectInfo("p1", "App", "/work/p1", 0)),
            fakeNodeAgents(ompConfigured = true),
        )
        val tiers = listOf("small", "good", "slow")
        tiers.forEach { tier ->
            val raw = tool(
                "task",
                """{"action":"start","projectId":"p1","tier":"$tier","name":"Builtin $tier","brief":"Builtin $tier"}""",
                "t-builtin-$tier",
            )
            assertTrue(parse(raw).containsKey("id"))
        }
        assertEquals(
            listOf("small", "good", "slow"),
            gateway.workerCreateRequests.map { it.profileId },
        )

        // First batch finishes before launching the next executor's batch (respects parallel cap).
        workers.replaceAuthoritative("node-1", workers.snapshot("node-1").map { it.copy(status = "idle") })
        gateway.workerCreateRequests.clear()
        settings.setChildAgentExecutor(ChildAgentExecutorIds.OMP)
        tiers.forEach { tier ->
            val raw = tool(
                "task",
                """{"action":"start","projectId":"p1","tier":"$tier","name":"Omp $tier","brief":"Omp $tier"}""",
                "t-omp-$tier",
            )
            assertTrue(parse(raw).containsKey("id"))
        }
        assertEquals(
            listOf("omp-small", "omp-good", "omp-slow"),
            gateway.workerCreateRequests.map { it.profileId },
        )
        assertEquals(3, gateway.workerCreateRequests.size)

        val invalid = tool("task", """{"action":"start","projectId":"p1","tier":"huge","name":"Bad","brief":"Bad"}""", "t-bad")
        assertEquals("invalid_tier", errorCode(invalid))
        assertEquals(3, gateway.workerCreateRequests.size)
    }

    @Test
    fun agentListReportsSingleSelectedExecutorAndConfiguredFlagPerNode() = runTest {
        nodeData.catalog.replace(
            "node-1",
            listOf(ProjectInfo("p1", "App", "/work/p1", 0)),
            fakeNodeAgents(ompConfigured = false),
        )
        settings.setChildAgentExecutor(ChildAgentExecutorIds.OMP)
        val rows = parse(tool("agent", """{"action":"list"}"""))["agents"]!!.jsonArray.map { it.jsonObject }
        assertEquals(3, rows.size)
        assertEquals(listOf("omp", "omp", "omp"), rows.map { it["executor"]!!.jsonPrimitive.content })
        assertEquals(
            listOf("omp-small", "omp-good", "omp-slow"),
            rows.map { it["profileId"]!!.jsonPrimitive.content },
        )
        assertEquals(listOf("smol", "task", "slow"), rows.map { it["role"]!!.jsonPrimitive.content })
        assertEquals(
            listOf(false, false, false),
            rows.map { it["configured"]!!.jsonPrimitive.content.toBoolean() },
        )
        assertEquals(
            listOf("omp Small", "omp Good", "omp Slow"),
            rows.map { it["profileName"]!!.jsonPrimitive.content },
        )
        assertEquals("Kimi K3.2 Flash", rows[0]["modelName"]!!.jsonPrimitive.content)
        assertEquals("high", rows[0]["effort"]!!.jsonPrimitive.content)
        assertEquals("kimi-code", rows[0]["provider"]!!.jsonPrimitive.content)
    }

    @Test
    fun catalogThirdExecutorAppearsAsOptionSelectsAndCreatesItsCatalogProfileId() = runTest {
        val agents = fakeNodeAgents() + fakeClaudeAgent(ChildAgentTier.SMALL)
        nodeData.catalog.replace(
            "node-1",
            listOf(ProjectInfo("p1", "App", "/work/p1", 0)),
            agents,
        )
        val items = agents.map { NodeAgentItem("node-1", "Studio", it) }
        assertEquals(listOf("builtin", "omp", "claude"), items.executorsFor(ChildAgentTier.SMALL))

        settings.setChildAgentExecutor("claude")
        assertEquals("claude", settings.getChildAgentExecutor())

        val created = tool(
            "task",
            """{"action":"start","projectId":"p1","tier":"small","name":"Claude small","brief":"Claude small"}""",
            "t-claude",
        )
        assertTrue(parse(created).containsKey("id"))
        assertEquals(listOf("claude-small"), gateway.workerCreateRequests.map { it.profileId })

        val rows = parse(tool("agent", """{"action":"list"}""", "list-claude"))["agents"]!!
            .jsonArray.map { it.jsonObject }
        val small = rows.first { it["tier"]!!.jsonPrimitive.content == "small" }
        assertEquals("claude", small["executor"]!!.jsonPrimitive.content)
        assertEquals("claude-small", small["profileId"]!!.jsonPrimitive.content)
        assertEquals(true, small["configured"]!!.jsonPrimitive.content.toBoolean())

        // Missing catalog rows for the single selected executor emit empty ids and configured:false.
        val rowsAll = parse(tool("agent", """{"action":"list"}""", "list-missing"))["agents"]!!
            .jsonArray.map { it.jsonObject }
        val good = rowsAll.first { it["tier"]!!.jsonPrimitive.content == "good" }
        assertEquals("claude", good["executor"]!!.jsonPrimitive.content)
        assertEquals("", good["profileId"]!!.jsonPrimitive.content)
        assertEquals("", good["profileName"]!!.jsonPrimitive.content)
        assertEquals(false, good["configured"]!!.jsonPrimitive.content.toBoolean())

        val absent = tool(
            "task",
            """{"action":"start","projectId":"p1","tier":"good","name":"No claude good","brief":"No claude good"}""",
            "t-good-claude",
        )
        assertEquals("no_such_agent_or_project", errorCode(absent))
        assertEquals(1, gateway.workerCreateRequests.size)
    }
}
