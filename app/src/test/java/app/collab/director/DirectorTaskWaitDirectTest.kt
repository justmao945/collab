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
import app.collab.net.NodeTransportException
import app.collab.storage.JvmAesGcmCipher
import app.collab.storage.SecretBox
import javax.crypto.KeyGenerator
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

class DirectorTaskWaitDirectTest {
    private lateinit var workers: WorkerSummaryStore
    private lateinit var gateway: FakeNodeGateway
    private lateinit var nodeData: FakeNodeDataStore
    private lateinit var chat: ChatStore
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
        chat = ChatStore(
            timelineDao = FakeTimelineDao(),
            pendingPromptDao = FakePendingPromptDao(),
            triggerDao = FakeTriggerDao(),
            transactions = InlineTestRunner,
            clock = { 1L },
        )
        val keyGen = KeyGenerator.getInstance("AES").apply { init(256) }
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
    fun unsyncedTerminalIdResolvesOnceFromNodeAndUpdatesStoreAndCard() = runTest {
        gateway.workers = listOf(worker("w-node", "idle", changedFiles = 3))
        var catchUps = 0
        workers.requestCatchUpCallback = { catchUps++ }

        val raw = tools.execute(
            ModelToolCall("wait", "task", """{"action":"wait","taskIds":["w-node"]}"""),
            "assistant:1",
        )
        val obj = parse(raw)
        assertEquals(false, obj["timedOut"]!!.jsonPrimitive.booleanOrNull)
        val task = obj["tasks"]!!.jsonArray.single().jsonObject
        assertEquals("w-node", task["id"]!!.jsonPrimitive.content)
        assertEquals("idle", task["status"]!!.jsonPrimitive.content)
        assertEquals(3, task["counts"]!!.jsonObject["changedFiles"]!!.jsonPrimitive.content.toInt())
        assertEquals(listOf("getWorker:w-node"), gateway.calls)
        assertTrue(gateway.calls.none { it.startsWith("abortWorker:") || it.startsWith("steerWorker:") })
        assertEquals("idle", workers.get("w-node")?.status)
        val card = runBlockingGetCard("w-node")
        assertNotNull("fetched worker must update the Chat task card", card)
        assertEquals("idle", card!!)
        assertEquals("task_wait must not depend on foreground catch-up", 0, catchUps)
    }

    @Test
    fun completionDrivenOnlyByGatewayWithNoStoreOrForegroundUpdate() = runTest {
        gateway.workers = listOf(worker("w-live", "running"))
        var catchUps = 0
        workers.requestCatchUpCallback = { catchUps++ }
        val wait = async {
            tools.execute(
                ModelToolCall("wait", "task", """{"action":"wait","taskIds":["w-live"],"timeoutSeconds":5}"""),
                "assistant:1",
            )
        }
        runCurrent()
        assertFalse("active fetched task must keep waiting", wait.isCompleted)
        assertEquals("running", workers.get("w-live")?.status)
        assertEquals("running", runBlockingGetCard("w-live"))
        assertTrue(
            "active fetched worker must update active tracking",
            nodeData.trackedActiveWorkers?.workerIds?.contains("w-live") == true,
        )
        assertEquals(listOf("getWorker:w-live"), gateway.calls)

        // Only the gateway changes; no foreground poll/store mutation occurs.
        gateway.workers = listOf(worker("w-live", "idle", changedFiles = 4))
        advanceTimeBy(TASK_WAIT_POLL_INTERVAL_MS)
        runCurrent()
        val obj = parse(wait.await())
        assertEquals(false, obj["timedOut"]!!.jsonPrimitive.booleanOrNull)
        val task = obj["tasks"]!!.jsonArray.single().jsonObject
        assertEquals("idle", task["status"]!!.jsonPrimitive.content)
        assertEquals(4, task["counts"]!!.jsonObject["changedFiles"]!!.jsonPrimitive.content.toInt())
        assertEquals("idle", workers.get("w-live")?.status)
        assertEquals("idle", runBlockingGetCard("w-live"))
        assertEquals(listOf("getWorker:w-live", "getWorker:w-live"), gateway.calls)
        assertEquals("task_wait must not trigger foreground catch-up", 0, catchUps)
    }

    @Test
    fun backgroundCancellationStopsPollingWithoutAbortingWorker() = runTest {
        workers.replaceAuthoritative("node-1", listOf(worker("w1", "running")))
        gateway.workers = listOf(worker("w1", "running"))
        var catchUps = 0
        workers.requestCatchUpCallback = { catchUps++ }
        val wait = launch {
            tools.execute(
                ModelToolCall("wait", "task", """{"action":"wait","taskIds":["w1"],"timeoutSeconds":30}"""),
                "assistant:1",
            )
        }
        runCurrent()
        advanceTimeBy(TASK_WAIT_POLL_INTERVAL_MS)
        runCurrent()
        assertEquals(listOf("getWorker:w1"), gateway.calls)

        wait.cancelAndJoin()
        val callsAtCancel = gateway.calls.size
        advanceTimeBy(5_000L)
        runCurrent()
        assertEquals("cancellation must stop the call-local poll", callsAtCancel, gateway.calls.size)
        assertEquals("running", workers.get("w1")?.status)
        assertTrue("wait cancellation must never abort Workers", gateway.calls.none { it.startsWith("abortWorker:") })
        assertTrue("wait must never steer Workers", gateway.calls.none { it.startsWith("steerWorker:") })
        assertEquals(0, catchUps)
    }

    @Test
    fun transientPollFailureRetriesUntilTerminalWithoutFabricatingCompletion() = runTest {
        workers.replaceAuthoritative("node-1", listOf(worker("w1", "running")))
        var attempts = 0
        gateway.getWorkerHandler = {
            attempts++
            if (attempts == 1) throw NodeTransportException("blip")
            worker("w1", "idle", changedFiles = 2)
        }
        val wait = async {
            tools.execute(
                ModelToolCall("wait", "task", """{"action":"wait","taskIds":["w1"],"timeoutSeconds":4}"""),
                "assistant:1",
            )
        }
        runCurrent()
        advanceTimeBy(TASK_WAIT_POLL_INTERVAL_MS)
        runCurrent()
        assertFalse("transient failure must keep waiting", wait.isCompleted)
        assertEquals("running", workers.get("w1")?.status)

        advanceTimeBy(TASK_WAIT_POLL_INTERVAL_MS)
        runCurrent()
        val obj = parse(wait.await())
        assertEquals(false, obj["timedOut"]!!.jsonPrimitive.booleanOrNull)
        val task = obj["tasks"]!!.jsonArray.single().jsonObject
        assertEquals("idle", task["status"]!!.jsonPrimitive.content)
        assertEquals(2, attempts)
        assertEquals("idle", workers.get("w1")?.status)
        assertEquals("idle", runBlockingGetCard("w1"))
    }

    @Test
    fun persistentPollFailuresReturnHonestTimeoutNotStaleSuccess() = runTest {
        workers.replaceAuthoritative("node-1", listOf(worker("w1", "running")))
        gateway.getWorkerHandler = { throw NodeTransportException("offline") }
        val wait = async {
            tools.execute(
                ModelToolCall("wait", "task", """{"action":"wait","taskIds":["w1"],"timeoutSeconds":2}"""),
                "assistant:1",
            )
        }
        advanceTimeBy(TASK_WAIT_POLL_INTERVAL_MS)
        runCurrent()
        assertFalse("still active while polls keep failing", wait.isCompleted)
        assertTrue("at least one direct poll must be attempted", gateway.calls.isNotEmpty())
        advanceTimeBy(TASK_WAIT_POLL_INTERVAL_MS)
        runCurrent()
        val obj = parse(wait.await())
        assertEquals(true, obj["timedOut"]!!.jsonPrimitive.booleanOrNull)
        val task = obj["tasks"]!!.jsonArray.single().jsonObject
        assertEquals("running", task["status"]!!.jsonPrimitive.content)
        assertEquals(true, task["timedOut"]!!.jsonPrimitive.booleanOrNull)
        assertTrue(gateway.calls.isNotEmpty())
        assertEquals("running", workers.get("w1")?.status)
        assertEquals("running", runBlockingGetCard("w1") ?: "running")
        assertTrue(gateway.calls.none { it.startsWith("abortWorker:") || it.startsWith("steerWorker:") })
    }

    @Test
    fun unsyncedFetchErrorsAreHonestAndDoNotFabricateWorkers() = runTest {
        gateway.getWorkerHandler = { throw NodeTransportException("offline") }
        val raw = tools.execute(
            ModelToolCall("wait", "task", """{"action":"wait","taskIds":["missing"]}"""),
            "assistant:1",
        )
        assertEquals("node_transport_error", errorCode(raw))
        assertNull(workers.get("missing"))
        assertNull(chat.getMessage(ChatStore.workerCardId("missing")))
        assertEquals(listOf("getWorker:missing"), gateway.calls)
    }

    @Test
    fun staleActiveResponseCannotOverwriteTerminalFromForegroundSync() = runTest {
        val active = worker("w1", "running", updatedAt = 1000)
        val terminal = worker("w1", "idle", changedFiles = 7, updatedAt = 2000)
            .copy(currentActivity = "foreground terminal")
        val staleActive = worker("w1", "running", updatedAt = 9000)
            .copy(currentActivity = "stale active response")
        workers.replaceAuthoritative("node-1", listOf(active))
        gateway.getWorkerHandler = {
            // Foreground sync commits terminal while the slow direct GET is in flight.
            workers.upsertDetail("node-1", terminal)
            staleActive
        }
        val wait = async {
            tools.execute(
                ModelToolCall("wait", "task", """{"action":"wait","taskIds":["w1"],"timeoutSeconds":3}"""),
                "assistant:1",
            )
        }
        runCurrent()
        advanceTimeBy(TASK_WAIT_POLL_INTERVAL_MS)
        runCurrent()
        val obj = parse(wait.await())
        val task = obj["tasks"]!!.jsonArray.single().jsonObject
        assertEquals("idle", task["status"]!!.jsonPrimitive.content)
        assertEquals("foreground terminal", task["currentActivity"]!!.jsonPrimitive.content)
        assertEquals(false, obj["timedOut"]!!.jsonPrimitive.booleanOrNull)
        assertEquals(terminal, workers.get("w1"))
        assertEquals("idle", runBlockingGetCard("w1"))
        assertNull(
            "stale active response must not enter active tracking",
            nodeData.trackedActiveWorkers,
        )
    }

    @Test
    fun directTerminalReplacesActiveEvenWhenUpdatedAtIsOlderAndProgressesToNewerTerminal() = runTest {
        workers.replaceAuthoritative("node-1", 
            listOf(worker("w1", "running", updatedAt = 5000)),
        )
        gateway.workers = listOf(
            worker("w1", "idle", changedFiles = 5, updatedAt = 1000)
                .copy(currentActivity = "direct terminal"),
        )
        val wait = async {
            tools.execute(
                ModelToolCall("wait", "task", """{"action":"wait","taskIds":["w1"],"timeoutSeconds":3}"""),
                "assistant:1",
            )
        }
        runCurrent()
        advanceTimeBy(TASK_WAIT_POLL_INTERVAL_MS)
        runCurrent()
        val terminal = parse(wait.await())
        val task = terminal["tasks"]!!.jsonArray.single().jsonObject
        assertEquals("idle", task["status"]!!.jsonPrimitive.content)
        assertEquals("direct terminal", task["currentActivity"]!!.jsonPrimitive.content)
        assertEquals("idle", workers.get("w1")?.status)
        assertEquals("direct terminal", workers.get("w1")?.currentActivity)

        val newerTerminal = worker("w1", "failed", changedFiles = 9, updatedAt = 6000)
            .copy(currentActivity = "newer terminal")
        val merged = workers.mergeObserved("node-1", newerTerminal)
        assertEquals(newerTerminal, merged)
        assertEquals(newerTerminal, workers.get("w1"))
        assertEquals("failed", workers.get("w1")?.status)
    }

    @Test
    fun missingResolutionAndActivePollBatchesBoundInFlightCallsToFour() = runTest {
        var inFlight = 0
        var maxInFlight = 0
        gateway.getWorkerHandler = { id ->
            inFlight++
            maxInFlight = maxOf(maxInFlight, inFlight)
            delay(10)
            inFlight--
            worker(id, "idle")
        }
        val missingIds = listOf("m8", "m7", "m6", "m5", "m4", "m3", "m2", "m1")
        val resolved = parse(
            tools.execute(
                ModelToolCall(
                    "wait",
                    "task",
                    """{"action":"wait","taskIds":${missingIds.joinToString(",", "[", "]") { "\"$it\"" }}}""",
                ),
                "assistant:1",
            ),
        )
        assertEquals(TASK_WAIT_MAX_IN_FLIGHT_HTTP, maxInFlight)
        assertEquals(
            missingIds,
            resolved["tasks"]!!.jsonArray.map { it.jsonObject["id"]!!.jsonPrimitive.content },
        )

        maxInFlight = 0
        inFlight = 0
        val activeIds = (1..8).map { "a$it" }
        workers.replaceAuthoritative("node-1", activeIds.map { worker(it, "running") })
        gateway.getWorkerHandler = { id ->
            inFlight++
            maxInFlight = maxOf(maxInFlight, inFlight)
            delay(10)
            inFlight--
            worker(id, "idle")
        }
        val completed = parse(
            tools.execute(
                ModelToolCall(
                    "wait",
                    "task",
                    """{"action":"wait","taskIds":${activeIds.joinToString(",", "[", "]") { "\"$it\"" }},"timeoutSeconds":2}""",
                ),
                "assistant:1",
            ),
        )
        assertEquals(TASK_WAIT_MAX_IN_FLIGHT_HTTP, maxInFlight)
        assertEquals(false, completed["timedOut"]!!.jsonPrimitive.booleanOrNull)
        assertEquals(
            activeIds,
            completed["tasks"]!!.jsonArray.map { it.jsonObject["id"]!!.jsonPrimitive.content },
        )
        assertTrue(activeIds.all { workers.get(it)?.status == "idle" })
    }

    private suspend fun runBlockingGetCard(workerId: String): String? =
        chat.timeline().firstOrNull { it.id == ChatStore.workerCardId(workerId) }?.status

    private fun worker(
        id: String,
        status: String,
        changedFiles: Int = 0,
        updatedAt: Long = 0,
    ) = WorkerSummary(
        id = id,
        name = id,
        status = status,
        updatedAt = updatedAt,
        counts = WorkerCounts(changedFiles = changedFiles),
    )

    private fun parse(raw: String): JsonObject =
        app.collab.net.NodeJson.parseToJsonElement(raw) as JsonObject

    private fun errorCode(raw: String): String =
        parse(raw)["error"]!!.jsonObject["code"]!!.jsonPrimitive.content
}
