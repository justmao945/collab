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
import app.collab.fakeNodeAgents
import app.collab.model.ChildAgentExecutorIds
import app.collab.model.ChildTierModelOverride
import app.collab.model.ModelToolCall
import app.collab.model.PairedNode
import app.collab.model.ProjectInfo
import app.collab.model.WorkerCreateRequest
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
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

class DirectorTierModelOverrideTest {
    private lateinit var nodeData: FakeNodeDataStore
    private lateinit var gateway: FakeNodeGateway
    private lateinit var settings: SettingsStore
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
        tools = DirectorTools(
            todos = TodoStore(FakeTodoDao(), clock = { 1000L }),
            settings = settings,
            memory = testMemoryStore(settings, { 1000L }),
            cache = nodeData,
            workers = WorkerSummaryStore(),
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

    private fun catalog() {
        nodeData.catalog.replace(
            "node-1",
            listOf(ProjectInfo("p1", "App", "/work/p1", 0)),
            fakeNodeAgents(ompConfigured = true),
        )
    }

    @Test
    fun builtinTaskStartCarriesTierOverrideToWorkerCreateRequest() = runTest {
        catalog()
        settings.saveBuiltinTierModelOverride(
            "small",
            ChildTierModelOverride("k3.1-pro", "max"),
        )
        val raw = tool(
            "task",
            """{"action":"start","projectId":"p1","tier":"small","name":"Override","brief":"Override"}""",
            "t-override",
        )
        assertTrue(parse(raw).containsKey("id"))
        val request = gateway.workerCreateRequests.single()
        assertEquals("small", request.profileId)
        assertEquals("k3.1-pro", request.model)
        assertEquals("max", request.effort)
    }

    @Test
    fun builtinTaskStartWithoutOverrideSendsNullModelAndEffort() = runTest {
        catalog()
        val raw = tool(
            "task",
            """{"action":"start","projectId":"p1","tier":"good","name":"Default","brief":"Default"}""",
            "t-default",
        )
        assertTrue(parse(raw).containsKey("id"))
        val request = gateway.workerCreateRequests.single()
        assertEquals("good", request.profileId)
        assertNull(request.model)
        assertNull(request.effort)
    }

    @Test
    fun ompTaskStartIgnoresBuiltinTierOverride() = runTest {
        catalog()
        settings.saveBuiltinTierModelOverride(
            "small",
            ChildTierModelOverride("k3.1-pro", "max"),
        )
        settings.setChildAgentExecutor(ChildAgentExecutorIds.OMP)
        val raw = tool(
            "task",
            """{"action":"start","projectId":"p1","tier":"small","name":"Omp","brief":"Omp"}""",
            "t-omp",
        )
        assertTrue(parse(raw).containsKey("id"))
        val request = gateway.workerCreateRequests.single()
        assertEquals("omp-small", request.profileId)
        assertNull(request.model)
        assertNull(request.effort)
    }

    @Test
    fun workerCreateRequestJsonOmitsNullOverridesAndEncodesPresentOnes() {
        val plain = NodeJson.encodeToJsonElement(
            WorkerCreateRequest.serializer(),
            WorkerCreateRequest("r1", "p1", "small", "Title", "Brief"),
        ) as JsonObject
        assertFalse(plain.containsKey("model"))
        assertFalse(plain.containsKey("effort"))

        val overridden = NodeJson.encodeToJsonElement(
            WorkerCreateRequest.serializer(),
            WorkerCreateRequest(
                "r1",
                "p1",
                "small",
                "Title",
                "Brief",
                model = "k3.1-pro",
                effort = "max",
            ),
        ) as JsonObject
        assertEquals("k3.1-pro", overridden["model"]!!.jsonPrimitive.content)
        assertEquals("max", overridden["effort"]!!.jsonPrimitive.content)
    }

    @Test
    fun agentListReflectsBuiltinOverrideOnlyForOverriddenTier() = runTest {
        catalog()
        settings.saveBuiltinTierModelOverride(
            "small",
            ChildTierModelOverride("k3.1-pro", "max"),
        )
        val rows = parse(tool("agent", """{"action":"list"}"""))["agents"]!!
            .jsonArray.map { it.jsonObject }
        val small = rows.first {
            it["tier"]!!.jsonPrimitive.content == "small" &&
                it["executor"]!!.jsonPrimitive.content == "builtin"
        }
        assertEquals("Kimi K3.1 Pro", small["modelName"]!!.jsonPrimitive.content)
        assertEquals("kimi-code", small["provider"]!!.jsonPrimitive.content)
        assertEquals("max", small["effort"]!!.jsonPrimitive.content)

        val good = rows.first {
            it["tier"]!!.jsonPrimitive.content == "good" &&
                it["executor"]!!.jsonPrimitive.content == "builtin"
        }
        assertEquals("DeepSeek V4.1 Flash", good["modelName"]!!.jsonPrimitive.content)
        assertEquals("high", good["effort"]!!.jsonPrimitive.content)
    }
}
