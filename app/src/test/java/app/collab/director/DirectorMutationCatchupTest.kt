package app.collab.director

import app.collab.TEST_CHANNEL_KEY
import app.collab.testLanEndpoint
import app.collab.FakeDocumentDao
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
import app.collab.storage.JvmAesGcmCipher
import app.collab.storage.SecretBox
import javax.crypto.KeyGenerator
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

class DirectorMutationCatchupTest {
    private lateinit var workers: WorkerSummaryStore
    private lateinit var nodeGateway: FakeNodeGateway
    private lateinit var settingsStore: SettingsStore
    private lateinit var tools: DirectorTools
    private lateinit var cancelConfirmation: TaskCancelConfirmationCoordinator

    @Before
    fun setUp() {
        val nodeData = FakeNodeDataStore(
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
        nodeData.catalog.replace(
            "node-1",
            listOf(ProjectInfo("p1", "Project", "/work", 0)),
            listOf(NodeAgent(id = "prof-1", name = "Builder")),
        )
        val keyGen = KeyGenerator.getInstance("AES").apply { init(256) }
        settingsStore = SettingsStore(
            FakeSettingsDao(),
            SecretBox(JvmAesGcmCipher(keyGen.generateKey())),
        )
        cancelConfirmation = TaskCancelConfirmationCoordinator()
        workers = WorkerSummaryStore()
        tools = DirectorTools(
            todos = TodoStore(FakeTodoDao(), clock = { 1000L }),
            settings = settingsStore,
            cache = nodeData,
            workers = workers,
            gateway = nodeGateway,
            directorGateway = FakeKimiGateway(),
            chat = ChatStore(
                timelineDao = FakeTimelineDao(),
                pendingPromptDao = FakePendingPromptDao(),
                triggerDao = FakeTriggerDao(),
                transactions = InlineTestRunner,
                clock = { 1000L },
            ),
            clock = { 1000L },
            cancelConfirmation = cancelConfirmation,
        )
    }

    @Test
    fun taskStatusReturnsMergedCurrentInsteadOfStaleGatewayResponse() = runTest {
        val current = WorkerSummary(
            id = "w1",
            name = "Builder",
            status = "idle",
            currentActivity = "fresh store state",
            updatedAt = 5000,
            elapsedMs = 4000,
        )
        workers.replaceAuthoritative("node-1", listOf(current))
        nodeGateway.workers = listOf(
            current.copy(status = "running", currentActivity = "stale gateway", updatedAt = 1000),
        )
        val raw = tools.execute(
            ModelToolCall("status", "task_status", """{"workerId":"w1"}"""),
            "assistant:1",
        )
        val status = parseObject(raw)
        assertEquals("idle", status["status"]!!.jsonPrimitive.content)
        assertEquals("fresh store state", status["currentActivity"]!!.jsonPrimitive.content)
        assertEquals("stale gateway response must not overwrite newer merged state", "idle", workers.get("w1")?.status)
    }

    @Test
    fun staleMutationResponsesNeverOverwriteNewerSummaryAndTriggerCatchUp() = runTest {
        val idle = WorkerSummary(
            id = "w1",
            name = "Builder",
            projectId = "p1",
            profileId = "prof-1",
            status = "idle",
            turn = 1,
            createdAt = 1000,
            updatedAt = 2000,
            elapsedMs = 3000,
            counts = app.collab.model.WorkerCounts(changedFiles = 1, testEvidence = 1),
        )
        workers.replaceAuthoritative("node-1", listOf(idle))
        var catchUps = 0
        workers.requestCatchUpCallback = { catchUps++ }
        nodeGateway.workers = listOf(idle)
        val staleQueued = idle.copy(status = "queued", turn = 0, updatedAt = 1000, elapsedMs = 0)
        nodeGateway.createWorkerHandler = { staleQueued }
        nodeGateway.steerHandler = { _, _, _ -> staleQueued }
        nodeGateway.abortHandler = { _, _ -> staleQueued }
        settingsStore.saveApiKey("k")

        val delegate = tools.execute(
            ModelToolCall(
                "rep_1",
                "task",
                """{"projectId":"p1","profileId":"prof-1","brief":"Build it"}""",
            ),
            "assistant:1",
        )
        assertEquals("idle", parseObject(delegate)["status"]!!.jsonPrimitive.content)
        assertEquals("idle", workers.get("w1")?.status)
        assertEquals(1, workers.get("w1")?.turn)
        assertTrue(catchUps >= 1)

        val beforeCatchUp = catchUps
        val steer = tools.execute(
            ModelToolCall("t_steer", "task_steer", """{"workerId":"w1","message":"Focus"}"""),
            "assistant:1",
        )
        assertEquals("idle", parseObject(steer)["status"]!!.jsonPrimitive.content)
        assertEquals("idle", workers.get("w1")?.status)

        val cancelJob = async {
            tools.execute(
                ModelToolCall("t_cancel", "task_cancel", """{"workerId":"w1"}"""),
                "assistant:1",
            )
        }
        val pending = awaitPending(cancelConfirmation)
        assertTrue(cancelConfirmation.confirm(pending.id))
        val cancelled = cancelJob.await()
        assertEquals("idle", parseObject(cancelled)["status"]!!.jsonPrimitive.content)
        assertEquals("idle", workers.get("w1")?.status)
        assertTrue(catchUps > beforeCatchUp)
    }

    private suspend fun awaitPending(
        confirmation: TaskCancelConfirmationCoordinator,
    ): PendingTaskCancelRequest = withTimeout(2_000) {
        while (confirmation.pending.value == null) delay(5)
        confirmation.pending.value!!
    }

    private fun parseObject(raw: String): JsonObject =
        app.collab.net.NodeJson.parseToJsonElement(raw) as JsonObject
}
