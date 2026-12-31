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
import app.collab.net.NodeJson
import app.collab.storage.JvmAesGcmCipher
import app.collab.storage.SecretBox
import app.collab.testLanEndpoint
import javax.crypto.KeyGenerator
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

class ApprovalGateTest {
    private lateinit var settings: SettingsStore
    private lateinit var nodeData: FakeNodeDataStore
    private lateinit var gateway: FakeNodeGateway
    private lateinit var approval: ApprovalConfirmationCoordinator
    private lateinit var schedules: ScheduleStore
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
        approval = ApprovalConfirmationCoordinator()
        schedules = ScheduleStore(settings) { 1_000L }
        tools = DirectorTools(
            todos = TodoStore(FakeTodoDao()) { 1_000L },
            settings = settings,
            cache = nodeData,
            workers = WorkerSummaryStore(),
            gateway = gateway,
            directorGateway = FakeKimiGateway(),
            chat = ChatStore(FakeTimelineDao(), FakePendingPromptDao(), FakeTriggerDao(), InlineTestRunner) { 1_000L },
            clock = { 1_000L },
            approvalConfirmation = approval,
            schedules = schedules,
        )
    }

    @Test
    fun taskGateDeclinesApprovesAndAutoPassesSameProjectTierForTrigger() = runBlocking {
        val call = ModelToolCall(
            "call-1",
            "task",
            """{"projectId":"p1","tier":"small","brief":"Implement the billing widget"}""",
        )
        val declinedJob = async { tools.execute(call, "assistant:prompt-1:0") }
        val declinedRequest = awaitApproval()
        assertEquals(PendingApprovalRequest.KIND_TASK, declinedRequest.kind)
        assertEquals("p1", declinedRequest.projectId)
        assertEquals("small", declinedRequest.tier)
        assertEquals("builtin", declinedRequest.executor)
        assertEquals("Implement the billing widget", declinedRequest.brief)
        assertTrue(approval.decline(declinedRequest.id))
        val declined = parse(declinedJob.await())
        assertEquals("declined_by_user", declined["error"]!!.jsonObject["code"]!!.jsonPrimitive.content)
        assertTrue("declined task must not create a worker", gateway.workerCreateRequests.isEmpty())

        val approvedJob = async { tools.execute(call, "assistant:prompt-1:0") }
        val request = awaitApproval()
        assertTrue(approval.approve(request.id))
        val created = parse(approvedJob.await())
        assertNotNull(created["id"]!!.jsonPrimitive.content)
        assertEquals(1, gateway.workerCreateRequests.size)

        // Second task in the same trigger for the same project+tier auto-passes without a dialog.
        val second = ModelToolCall(
            "call-2",
            "task",
            """{"projectId":"p1","tier":"small","brief":"Second independent workstream"}""",
        )
        val secondResult = withTimeout(2_000) {
            val job = async { tools.execute(second, "assistant:prompt-1:1") }
            job.await()
        }
        assertNull("second task must not prompt again", approval.pending.value)
        assertEquals(2, gateway.workerCreateRequests.size)
        assertTrue(parse(secondResult)["id"]!!.jsonPrimitive.content.isNotBlank())
    }

    @Test
    fun autoApproveSettingSkipsDialogForTaskAndSchedule() = runBlocking {
        settings.setAutoApprove(true)
        val task = tools.execute(
            ModelToolCall(
                "call-auto",
                "task",
                """{"projectId":"p1","tier":"good","brief":"Auto-approved work"}""",
            ),
            "assistant:prompt-2:0",
        )
        assertNull(approval.pending.value)
        assertTrue(parse(task).toString(), parse(task).containsKey("id"))
        assertEquals(1, gateway.workerCreateRequests.size)

        val schedule = tools.execute(
            ModelToolCall(
                "s-auto",
                "schedule_add",
                """{"name":"Auto","prompt":"Run it","kind":"interval","everyMinutes":30}""",
            ),
            "assistant:prompt-2:1",
        )
        assertNull(approval.pending.value)
        assertTrue(parse(schedule)["schedule"]!!.jsonObject["id"]!!.jsonPrimitive.content.isNotBlank())
        assertEquals(1, schedules.snapshot().size)
    }

    @Test
    fun scheduleAddDeclineLeavesNoSchedule() = runBlocking {
        val job = async {
            tools.execute(
                ModelToolCall(
                    "s1",
                    "schedule_add",
                    """{"name":"Review","prompt":"Review open tasks","kind":"interval","everyMinutes":60}""",
                ),
                "assistant:prompt-3:0",
            )
        }
        val request = awaitApproval()
        assertEquals(PendingApprovalRequest.KIND_SCHEDULE, request.kind)
        assertTrue(approval.decline(request.id))
        val result = parse(job.await())
        assertEquals("declined_by_user", result["error"]!!.jsonObject["code"]!!.jsonPrimitive.content)
        assertTrue(schedules.snapshot().isEmpty())
    }

    private suspend fun awaitApproval(): PendingApprovalRequest = withTimeout(2_000) {
        while (approval.pending.value == null) delay(5)
        approval.pending.value!!
    }

    private fun parse(raw: String): JsonObject = NodeJson.parseToJsonElement(raw) as JsonObject
}
