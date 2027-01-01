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
import app.collab.data.ScheduleStore
import app.collab.data.SettingsStore
import app.collab.data.TodoStore
import app.collab.data.WorkerSummaryStore
import app.collab.fakeNodeAgents
import app.collab.model.ModelToolCall
import app.collab.model.PairedNode
import app.collab.model.ProjectInfo
import app.collab.model.WorkerSummary
import app.collab.net.NodeJson
import app.collab.storage.JvmAesGcmCipher
import app.collab.storage.SecretBox
import app.collab.testLanEndpoint
import javax.crypto.KeyGenerator
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

class ApprovalGateTest {
    private lateinit var settings: SettingsStore
    private lateinit var nodeData: FakeNodeDataStore
    private lateinit var gateway: FakeNodeGateway
    private lateinit var schedules: ScheduleStore
    private lateinit var workers: WorkerSummaryStore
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
        schedules = ScheduleStore(settings) { 1_000L }
        workers = WorkerSummaryStore()
        tools = DirectorTools(
            todos = TodoStore(FakeTodoDao()) { 1_000L },
            settings = settings,
            memory = testMemoryStore(settings, { 1_000L }),
            cache = nodeData,
            workers = workers,
            gateway = gateway,
            directorGateway = FakeKimiGateway(),
            chat = ChatStore(FakeTimelineDao(), FakePendingPromptDao(), FakeTriggerDao(), InlineTestRunner) { 1_000L },
            clock = { 1_000L },
            schedules = schedules,
        )
    }

    @Test
    fun taskAndScheduleActImmediatelyWithoutApproval() = runBlocking {
        val task = tools.execute(
            ModelToolCall(
                "call-1",
                "task",
                """{"action":"start","projectId":"p1","tier":"good","name":"Implement billing widget","brief":"Implement the billing widget"}""",
            ),
            "assistant:prompt-1:0",
        )
        val created = parse(task)
        assertTrue(created["id"]!!.jsonPrimitive.content.isNotBlank())
        assertEquals(1, gateway.workerCreateRequests.size)

        val schedule = tools.execute(
            ModelToolCall(
                "s1",
                "schedule",
                """{"action":"add","name":"Review","prompt":"Review open tasks","kind":"interval","everyMinutes":60}""",
            ),
            "assistant:prompt-1:1",
        )
        assertTrue(parse(schedule)["schedule"]!!.jsonObject["id"]!!.jsonPrimitive.content.isNotBlank())
        assertEquals(2, schedules.snapshot().size)
        assertTrue(schedules.snapshot().any { it.builtin && it.id == ScheduleStore.BUILTIN_CONSOLIDATE_ID })
    }

    @Test
    fun duplicateActiveBriefIsReusedWithoutCreatingSecondWorker() = runBlocking {
        gateway.createWorkerHandler = { request ->
            WorkerSummary(
                id = "w-dup",
                name = "Worker",
                projectId = request.projectId,
                profileId = request.profileId,
                status = "queued",
                createdAt = 1_000L,
                updatedAt = 1_000L,
            )
        }
        val call = ModelToolCall(
            "call-dup",
            "task",
            """{"action":"start","projectId":"p1","tier":"small","name":"Implement widget","brief":"Implement the widget"}""",
        )
        val first = parse(tools.execute(call, "assistant:prompt-1:0"))
        val second = parse(tools.execute(call, "assistant:prompt-1:1"))
        assertEquals("w-dup", first["id"]!!.jsonPrimitive.content)
        assertEquals("w-dup", second["id"]!!.jsonPrimitive.content)
        assertEquals(1, gateway.workerCreateRequests.size)
    }

    @Test
    fun scheduleAddValidationStillRejectsInvalidCadence() = runBlocking {
        val bad = tools.execute(
            ModelToolCall(
                "s-bad",
                "schedule",
                """{"action":"add","name":"Bad","prompt":"x","kind":"interval","everyMinutes":5}""",
            ),
            "assistant:1",
        )
        assertEquals("invalid_arguments", parse(bad)["error"]!!.jsonObject["code"]!!.jsonPrimitive.content)
        val schedulesJson = parse(tools.execute(ModelToolCall("s-list", "schedule", """{"action":"list"}"""), "assistant:1"))
        assertEquals(1, schedulesJson["schedules"]!!.jsonArray.size)
        assertEquals(
            ScheduleStore.BUILTIN_CONSOLIDATE_ID,
            schedulesJson["schedules"]!!.jsonArray[0].jsonObject["id"]!!.jsonPrimitive.content,
        )
    }

    private fun parse(raw: String): JsonObject = NodeJson.parseToJsonElement(raw) as JsonObject
}
