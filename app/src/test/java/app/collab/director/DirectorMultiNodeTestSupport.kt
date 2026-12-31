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
import app.collab.fakeBuiltinAgent
import app.collab.fakeOmpAgent
import app.collab.model.ChildAgentExecutorId
import app.collab.model.ChildAgentExecutorIds
import app.collab.model.ChildAgentTier
import app.collab.model.ModelToolCall
import app.collab.model.NodeAgent
import app.collab.model.PairedNode
import app.collab.model.ProjectInfo
import app.collab.model.WorkerSummary
import app.collab.net.NodeJson
import app.collab.storage.JvmAesGcmCipher
import app.collab.storage.SecretBox
import app.collab.testLanEndpoint
import app.collab.testPairedNode
import javax.crypto.KeyGenerator
import kotlinx.coroutines.delay
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Before

/** Shared two-node fixture and catalog/tool helpers for the Director multi-node tests. */
abstract class DirectorMultiNodeFixture {
    protected lateinit var nodeData: FakeNodeDataStore
    protected lateinit var gateway: FakeNodeGateway
    protected lateinit var workers: WorkerSummaryStore
    protected lateinit var selection: NodeSelectionConfirmationCoordinator
    protected lateinit var tools: DirectorTools
    protected lateinit var settings: SettingsStore
    protected lateinit var node1: PairedNode
    protected lateinit var node2: PairedNode

    @Before
    fun setUp() {
        node1 = testPairedNode(
            nodeId = "node-1",
            nodeName = "Studio",
            deviceId = "device-1",
            token = "token-1",
        ).copy(key = TEST_CHANNEL_KEY, endpoints = listOf(testLanEndpoint("127.0.0.1", 7443)))
        node2 = testPairedNode(
            nodeId = "node-2",
            nodeName = "Laptop",
            deviceId = "device-2",
            token = "token-2",
        ).copy(key = TEST_CHANNEL_KEY, endpoints = listOf(testLanEndpoint("127.0.0.2", 7443)))
        nodeData = FakeNodeDataStore(paired = node1).also { it.addPaired(node2) }
        gateway = FakeNodeGateway()
        workers = WorkerSummaryStore()
        selection = NodeSelectionConfirmationCoordinator()
        val keyGen = KeyGenerator.getInstance("AES").apply { init(256) }
        settings = SettingsStore(
            FakeSettingsDao(),
            SecretBox(JvmAesGcmCipher(keyGen.generateKey())),
        )
        kotlinx.coroutines.runBlocking { settings.setAutoApprove(true) }
        tools = DirectorTools(
            todos = TodoStore(FakeTodoDao(), clock = { 1000L }),
            settings = settings,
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
            nodeSelectionConfirmation = selection,
        )
    }

    protected fun catalogs(
        nodeId: String,
        projects: List<ProjectInfo>,
        agents: List<NodeAgent>,
    ) {
        nodeData.catalog.replace(nodeId, projects, agents)
    }

    protected fun project(id: String, name: String = id) =
        ProjectInfo(id = id, name = name, root = "/work/$id", activeWorkers = 0)

    protected fun agent(
        tier: ChildAgentTier = ChildAgentTier.SMALL,
        executor: ChildAgentExecutorId = ChildAgentExecutorIds.BUILTIN,
        configured: Boolean = true,
    ): NodeAgent = if (executor == ChildAgentExecutorIds.BUILTIN) {
        fakeBuiltinAgent(tier).copy(configured = configured)
    } else {
        fakeOmpAgent(tier, configured)
    }

    protected fun worker(id: String, status: String = "running") = WorkerSummary(
        id = id,
        name = "Worker $id",
        projectId = "p1",
        profileId = "small",
        status = status,
        createdAt = 1000,
        updatedAt = 1000,
    )

    protected suspend fun tool(name: String, args: String, callId: String = "call-$name") =
        tools.execute(ModelToolCall(id = callId, name = name, arguments = args), "assistant:1")

    protected suspend fun awaitPending(): PendingNodeSelectionRequest = withTimeout(2_000) {
        while (selection.pending.value == null) delay(5)
        selection.pending.value!!
    }

    protected fun parse(raw: String): JsonObject = NodeJson.parseToJsonElement(raw) as JsonObject

    protected fun error(raw: String): JsonObject =
        parse(raw)["error"]!!.jsonObject

    protected fun errorCode(raw: String): String = error(raw)["code"]!!.jsonPrimitive.content
}
