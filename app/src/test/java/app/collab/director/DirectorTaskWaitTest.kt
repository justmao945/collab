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
import app.collab.model.PairedNode
import app.collab.model.WorkerCounts
import app.collab.model.WorkerSummary
import app.collab.model.WorkerUsage
import app.collab.storage.JvmAesGcmCipher
import app.collab.storage.SecretBox
import javax.crypto.KeyGenerator
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

class DirectorTaskWaitTest {
    private lateinit var workers: WorkerSummaryStore
    private lateinit var gateway: FakeNodeGateway
    private lateinit var nodeData: FakeNodeDataStore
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
        gateway = FakeNodeGateway()
        val keyGen = KeyGenerator.getInstance("AES").apply { init(256) }
        val chat = ChatStore(
            timelineDao = FakeTimelineDao(),
            pendingPromptDao = FakePendingPromptDao(),
            triggerDao = FakeTriggerDao(),
            transactions = InlineTestRunner,
            clock = { 1L },
        )
        val settings = SettingsStore(FakeSettingsDao(), SecretBox(JvmAesGcmCipher(keyGen.generateKey())))
        workers = WorkerSummaryStore()
        tools = DirectorTools(
            todos = TodoStore(FakeTodoDao(), clock = { 1L }),
            settings = settings,
            memory = testMemoryStore(settings, { 1L }),
            cache = nodeData,
            workers = workers,
            gateway = gateway,
            directorGateway = FakeKimiGateway(),
            chat = chat,
            clock = { 1L },
        )
    }

    @Test
    fun terminalTasksReturnImmediatelyInCallerOrderDedupedWithStatsOnly() = runTest {
        workers.replaceAuthoritative("node-1", 
            listOf(
                worker("w-idle", "idle", changedFiles = 2, testEvidence = 1),
                worker("w-failed", "failed", changedFiles = 0, testEvidence = 0),
            ),
        )
        val raw = tools.execute(
            ModelToolCall(
                "wait1",
                "task",
                """{"action":"wait","taskIds":["w-failed","w-idle","w-failed"]}""",
            ),
            "assistant:1",
        )
        val obj = parse(raw)
        assertFalse("terminal tasks must not report timeout", obj["timedOut"]!!.jsonPrimitive.booleanOrNull == true)
        val tasks = obj["tasks"]!!.jsonArray
        assertEquals(listOf("w-failed", "w-idle"), tasks.map { it.jsonObject["id"]!!.jsonPrimitive.content })
        val idle = tasks[1].jsonObject
        assertEquals("idle", idle["status"]!!.jsonPrimitive.content)
        assertEquals(2, idle["counts"]!!.jsonObject["changedFiles"]!!.jsonPrimitive.intOrNull)
        assertFalse(tasks[0].jsonObject["timedOut"]!!.jsonPrimitive.booleanOrNull == true)
        assertFalse("summary-only response has no result", idle.containsKey("result"))
        assertFalse("summary-only response has no brief", idle.containsKey("brief"))
        assertFalse("summary-only response has no output", idle.containsKey("output"))
        assertTrue("wait never talks to the Node", gateway.calls.isEmpty())
    }

    @Test
    fun invalidAndUnknownTaskWaitArgumentsFailDeterministically() = runTest {
        workers.replaceAuthoritative("node-1", listOf(worker("w1", "idle")))
        val invalidCases = listOf(
            """{"action":"wait","taskIds":[]}""",
            """{"action":"wait","taskIds":"w1"}""",
            """{"action":"wait","taskIds":[1]}""",
            """{"action":"wait","taskIds":[" "]}""",
            """{"action":"wait","taskIds":["w1"],"timeoutSeconds":0}""",
            """{"action":"wait","taskIds":["w1"],"timeoutSeconds":121}""",
            """{"action":"wait","taskIds":["w1"],"timeoutSeconds":"5"}""",
            """{"action":"wait","taskIds":["w1"],"extra":true}""",
        )
        for (args in invalidCases) {
            val raw = tools.execute(ModelToolCall("bad", "task", args), "assistant:1")
            assertEquals("$args -> ${parse(raw)}", "invalid_arguments", errorCode(raw))
        }
        assertTrue("invalid arguments must not talk to the Node", gateway.calls.isEmpty())

        val unknown = tools.execute(
            ModelToolCall("bad", "task", """{"action":"wait","taskIds":["w1","missing"]}"""),
            "assistant:1",
        )
        assertEquals("unknown_task", errorCode(unknown))
        assertEquals(listOf("getWorker:missing"), gateway.calls)
    }

    @Test
    fun taskWaitWaitsForAllAndNeverCancelsWorkers() = runTest {
        workers.replaceAuthoritative("node-1", 
            listOf(worker("w2", "queued"), worker("w1", "running")),
        )
        gateway.workers = listOf(worker("w1", "running"), worker("w2", "queued"))
        val wait = async {
            tools.execute(
                ModelToolCall("wait", "task", """{"action":"wait","taskIds":["w1","w2"],"timeoutSeconds":5}"""),
                "assistant:1",
            )
        }
        runCurrent()
        assertFalse("wait must stay pending while workers are active", wait.isCompleted)
        advanceTimeBy(TASK_WAIT_POLL_INTERVAL_MS)
        runCurrent()
        assertFalse("wait must stay pending while Node reports active", wait.isCompleted)
        gateway.workers = listOf(worker("w1", "idle"), worker("w2", "failed"))
        advanceTimeBy(TASK_WAIT_POLL_INTERVAL_MS)
        runCurrent()
        advanceUntilIdle()
        val obj = parse(wait.await())
        assertTrue(obj["timedOut"]!!.jsonPrimitive.booleanOrNull == false)
        assertEquals(
            listOf("w1", "w2"),
            obj["tasks"]!!.jsonArray.map { it.jsonObject["id"]!!.jsonPrimitive.content },
        )
        assertEquals(
            "waiting must not reorder or clear workers",
            listOf("w2", "w1"),
            workers.snapshot().map { it.id },
        )
        assertTrue("wait must not abort workers", gateway.calls.none { it.startsWith("abortWorker:") })
        assertTrue("wait must not steer workers", gateway.calls.none { it.startsWith("steerWorker:") })
    }

    @Test
    fun timeoutReturnsHonestPerTaskStatusAndCancellationOnlyStopsWait() = runTest {
        workers.replaceAuthoritative("node-1", 
            listOf(worker("w1", "running"), worker("w2", "idle")),
        )
        gateway.workers = listOf(worker("w1", "running"))
        val wait = async {
            tools.execute(
                ModelToolCall("timeout", "task", """{"action":"wait","taskIds":["w1","w2"],"timeoutSeconds":3}"""),
                "assistant:1",
            )
        }
        advanceTimeBy(3_000L)
        runCurrent()
        val obj = parse(wait.await())
        assertTrue(obj["timedOut"]!!.jsonPrimitive.booleanOrNull == true)
        val tasks = obj["tasks"]!!.jsonArray
        assertEquals("w1", tasks[0].jsonObject["id"]!!.jsonPrimitive.content)
        assertEquals("running", tasks[0].jsonObject["status"]!!.jsonPrimitive.content)
        assertTrue(tasks[0].jsonObject["timedOut"]!!.jsonPrimitive.booleanOrNull == true)
        assertEquals("idle", tasks[1].jsonObject["status"]!!.jsonPrimitive.content)
        assertFalse(tasks[1].jsonObject["timedOut"]!!.jsonPrimitive.booleanOrNull == true)
        assertEquals("running", workers.get("w1")?.status)
        assertTrue(gateway.calls.any { it == "getWorker:w1" })
        assertTrue("terminal cached task must not be polled", gateway.calls.none { it == "getWorker:w2" })

        val cancelled = launch {
            tools.execute(
                ModelToolCall("cancel", "task", """{"action":"wait","taskIds":["w1"],"timeoutSeconds":30}"""),
                "assistant:1",
            )
        }
        advanceTimeBy(TASK_WAIT_POLL_INTERVAL_MS)
        runCurrent()
        cancelled.cancelAndJoin()
        val callsAfterCancel = gateway.calls.size
        advanceTimeBy(5_000L)
        runCurrent()
        assertEquals("cancellation must stop all polling", callsAfterCancel, gateway.calls.size)
        assertEquals("running", workers.get("w1")?.status)
        assertTrue("cancelling wait must not abort the worker", gateway.calls.none { it.startsWith("abortWorker:") })
        assertNull(gateway.calls.firstOrNull { it.startsWith("steerWorker:") })
    }

    private fun worker(
        id: String,
        status: String,
        changedFiles: Int = 0,
        testEvidence: Int = 0,
    ) = WorkerSummary(
        id = id,
        name = id,
        status = status,
        usage = WorkerUsage(requests = 1, inputTokens = 100, outputTokens = 20),
        counts = WorkerCounts(changedFiles = changedFiles, testEvidence = testEvidence),
    )

    private fun parse(raw: String): JsonObject =
        app.collab.net.NodeJson.parseToJsonElement(raw) as JsonObject

    private fun errorCode(raw: String): String =
        parse(raw)["error"]!!.jsonObject["code"]!!.jsonPrimitive.content
}
