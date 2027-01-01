package app.collab.director

import app.collab.TEST_CHANNEL_KEY
import app.collab.testLanEndpoint
import app.collab.FakeNodeDataStore
import app.collab.FakeNodeGateway
import app.collab.FakePendingPromptDao
import app.collab.FakeSettingsDao
import app.collab.FakeTimelineDao
import app.collab.FakeTodoDao
import app.collab.FakeTriggerDao
import app.collab.InlineTestRunner
import app.collab.data.ChatStore
import app.collab.data.SettingsStore
import app.collab.data.TodoStore
import app.collab.data.WorkerSummaryStore
import app.collab.model.ModelToolCall
import app.collab.model.NodeAgent
import app.collab.model.PairedNode
import app.collab.model.ProjectInfo
import app.collab.model.WorkerSummary
import app.collab.net.NodeJson
import app.collab.storage.JvmAesGcmCipher
import app.collab.storage.SecretBox
import javax.crypto.KeyGenerator
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Before
import org.junit.Test

class DirectorStalePairingTest {
    private lateinit var nodeData: FakeNodeDataStore
    private lateinit var nodeGateway: FakeNodeGateway
    private lateinit var workers: WorkerSummaryStore
    private lateinit var chat: ChatStore
    private lateinit var todoDao: FakeTodoDao
    private lateinit var tools: DirectorTools

    @Before
    fun setUp() {
        nodeData = FakeNodeDataStore(
            paired = PairedNode(
                nodeId = "node-1",
                key = TEST_CHANNEL_KEY,
                endpoints = listOf(testLanEndpoint("collab.example", 7443)),

                nodeName = "Test",
                deviceId = "device-1",
                token = "token-1",
                pairedAt = 1,
            ),
        )
        nodeGateway = FakeNodeGateway()
        workers = WorkerSummaryStore()
        chat = ChatStore(
            timelineDao = FakeTimelineDao(),
            pendingPromptDao = FakePendingPromptDao(),
            triggerDao = FakeTriggerDao(),
            transactions = InlineTestRunner,
            clock = { 1L },
        )
        val keyGen = KeyGenerator.getInstance("AES").apply { init(256) }
        val settings = SettingsStore(FakeSettingsDao(), SecretBox(JvmAesGcmCipher(keyGen.generateKey())))
        todoDao = FakeTodoDao()
        tools = DirectorTools(
            todos = TodoStore(todoDao, clock = { 1L }),
            settings = settings,
            memory = testMemoryStore(settings, { 1L }),
            cache = nodeData,
            workers = workers,
            gateway = nodeGateway,
            directorGateway = FakeKimiGateway(),
            chat = chat,
            clock = { 1L },
        )
    }

    @Test
    fun taskResponseAfterUnpairDoesNotPublishWorkerCardOrTracking() = runTest {
        nodeData.catalog.replace(
            "node-1",
            listOf(ProjectInfo("p1", "Project", "/work", 0)),
            app.collab.fakeNodeAgents(),
        )
        nodeGateway.createWorkerHandler = {
            nodeData.paired = null
            worker("w-created")
        }
        val raw = tools.execute(
            ModelToolCall(
                "create",
                "task",
                """{"action":"start","projectId":"p1","tier":"small","name":"Do the work","brief":"Do the work"}""",
            ),
            "assistant:1",
        )
        assertEquals("pairing_changed", errorCode(raw))
        assertEquals(1, nodeGateway.calls.count { it.startsWith("createWorker:") })
        assertEquals(emptyList<WorkerSummary>(), workers.snapshot())
        assertNull(chat.getMessage(ChatStore.workerCardId("w-created")))
        assertNull(nodeData.trackedActiveWorkers)
    }

    @Test
    fun projectListAfterUnpairDoesNotWriteStaleProjectsIntoCache() = runTest {
        nodeGateway.projectListHandler = {
            nodeData.paired = null
            listOf(ProjectInfo("p1", "App", "/root", 0))
        }
        val raw = tools.execute(ModelToolCall("projects", "project", """{"action":"list"}"""), "assistant:1")
        assertEquals("pairing_changed", errorCode(raw))
        assertEquals(emptyList<ProjectInfo>(), nodeData.projects)
    }

    @Test
    fun agentListAfterPairingChangeDoesNotWriteStaleAgentsIntoCache() = runTest {
        nodeGateway.getAgentsHandler = {
            nodeData.paired = pairedNode(deviceId = "device-other")
            app.collab.fakeNodeAgents()
        }
        val raw = tools.execute(ModelToolCall("agents", "agent", """{"action":"list"}"""), "assistant:1")
        assertEquals("pairing_changed", errorCode(raw))
        assertEquals(emptyList<NodeAgent>(), nodeData.agents)
    }

    @Test
    fun replayedTodoAddForSameAssistantCallReturnsExistingItem() = runTest {
        val call = ModelToolCall(
            "todo_call_1",
            "todo",
            """{"action":"add","text":"Keep this one"}""",
        )
        val first = NodeJson.parseToJsonElement(tools.execute(call, "assistant:1")) as JsonObject
        val second = NodeJson.parseToJsonElement(tools.execute(call, "assistant:1")) as JsonObject
        val firstTodo = first["todo"]!!.jsonObject
        val secondTodo = second["todo"]!!.jsonObject
        assertEquals(firstTodo["id"]!!.jsonPrimitive.content, secondTodo["id"]!!.jsonPrimitive.content)
        assertEquals(1, todoDao.getAll().size)
    }

    @Test
    fun taskWaitResolutionAfterPairingChangeDoesNotPublishWorkerOrCard() = runTest {
        nodeGateway.getWorkerHandler = {
            nodeData.paired = null
            worker("w-direct")
        }
        val raw = tools.execute(
            ModelToolCall("wait", "task", """{"action":"wait","taskIds":["w-direct"],"timeoutSeconds":5}"""),
            "assistant:1",
        )
        assertEquals("pairing_changed", errorCode(raw))
        assertEquals(emptyList<WorkerSummary>(), workers.snapshot())
        assertNull(chat.getMessage(ChatStore.workerCardId("w-direct")))
        assertNull(nodeData.trackedActiveWorkers)
    }

    private fun worker(id: String) = WorkerSummary(
        id = id,
        name = id,
        projectId = "p1",
        profileId = "agent-1",
        status = "queued",
        createdAt = 1000,
        updatedAt = 1000,
    )

    private fun pairedNode(deviceId: String) = PairedNode(
        nodeId = "node-1",
        key = TEST_CHANNEL_KEY,
        endpoints = listOf(testLanEndpoint("collab.example", 7443)),

        nodeName = "Test",
        deviceId = deviceId,
        token = "token-1",
        pairedAt = 1,
    )

    private fun errorCode(raw: String): String =
        (NodeJson.parseToJsonElement(raw) as JsonObject)["error"]!!.jsonObject["code"]!!
            .jsonPrimitive.content
}
