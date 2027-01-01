package app.collab.director

import app.collab.FakePendingPromptDao
import app.collab.FakeSettingsDao
import app.collab.FakeTimelineDao
import app.collab.FakeTodoDao
import app.collab.FakeTriggerDao
import app.collab.InlineTestRunner
import app.collab.data.ChatStore
import app.collab.data.SettingsStore
import app.collab.data.TodoStore
import app.collab.model.ModelToolCall
import app.collab.net.NodeException
import app.collab.storage.JvmAesGcmCipher
import app.collab.storage.SecretBox
import javax.crypto.KeyGenerator
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
class DirectorMultiNodeWorkerRoutingTest : DirectorMultiNodeFixture() {
    @Test
    fun knownWorkerUsesStoreNodeWithoutSearchingOtherNodes() = runTest {
        workers.replaceAuthoritative("node-1", listOf(worker("w1", "idle")))
        gateway.nodeWorkers["node-1"] = listOf(worker("w1", "idle"))
        gateway.nodeWorkers["node-2"] = listOf(worker("w1", "running"))

        val raw = tool("task", """{"action":"status","workerId":"w1"}""")
        assertEquals("idle", parse(raw)["status"]!!.jsonPrimitive.content)
        assertEquals(listOf("node-1" to "w1"), gateway.workerLookups)
        assertEquals("node-1", workers.nodeIdFor("w1"))
        assertEquals("idle", workers.get("w1", "node-1")?.status)
        assertNull(workers.get("w1", "node-2"))
    }

    @Test
    fun unknownWorkerQueriesAllNodesInParallelAndResolvesUniqueOwner() = runTest {
        var inFlight = 0
        var maxInFlight = 0
        gateway.getWorkerConnectionHandler = { connection, id ->
            inFlight++
            maxInFlight = maxOf(maxInFlight, inFlight)
            try {
                delay(10)
                if (connection.nodeId == "node-2") worker(id, "idle") else {
                    throw NodeException(404, "not_found", "missing")
                }
            } finally {
                inFlight--
            }
        }

        val raw = tool("task", """{"action":"status","workerId":"w-remote"}""")
        assertEquals("w-remote", parse(raw)["id"]!!.jsonPrimitive.content)
        assertEquals(2, maxInFlight)
        assertEquals(setOf("node-1", "node-2"), gateway.workerLookups.map { it.first }.toSet())
        assertEquals("node-2", workers.nodeIdFor("w-remote"))
        assertNotNull(workers.get("w-remote", "node-2"))
    }

    @Test
    fun unknownWorkerOnEveryNodeReturnsUnknownTask() = runTest {
        val raw = tool("task", """{"action":"status","workerId":"missing"}""")
        assertEquals("unknown_task", errorCode(raw))
        assertEquals(setOf("node-1", "node-2"), gateway.workerLookups.map { it.first }.toSet())
        assertTrue(workers.snapshot().isEmpty())
    }

    @Test
    fun ambiguousWorkerReturnsNodeAmbiguousWithCandidates() = runTest {
        gateway.nodeWorkers["node-1"] = listOf(worker("same", "idle"))
        gateway.nodeWorkers["node-2"] = listOf(worker("same", "idle"))

        val raw = tool("task", """{"action":"status","workerId":"same"}""")
        assertEquals("node_ambiguous", errorCode(raw))
        val candidates = error(raw)["candidates"]!!.jsonArray
        assertEquals(2, candidates.size)
        assertEquals("node-1", candidates[0].jsonObject["nodeId"]!!.jsonPrimitive.content)
        assertEquals("same", candidates[0].jsonObject["workerId"]!!.jsonPrimitive.content)
        assertTrue(workers.snapshot().isEmpty())
        assertEquals(setOf("node-1", "node-2"), gateway.workerLookups.map { it.first }.toSet())
    }

    @Test
    fun steerAndCancelResolveUnknownWorkerToOwningNode() = runTest {
        gateway.nodeWorkers["node-2"] = listOf(worker("w-remote"))
        val cancelCoordinator = TaskCancelConfirmationCoordinator()
        val cancelSettings = SettingsStore(
            FakeSettingsDao(),
            SecretBox(JvmAesGcmCipher(KeyGenerator.getInstance("AES").apply { init(256) }.generateKey())),
        )
        val cancelTools = DirectorTools(
            todos = TodoStore(FakeTodoDao(), clock = { 1000L }),
            settings = cancelSettings,
            memory = testMemoryStore(cancelSettings, { 1000L }),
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
            cancelConfirmation = cancelCoordinator,
        )
        val cancelPending = async {
            cancelTools.execute(
                ModelToolCall("cancel-remote", "task", """{"action":"cancel","workerId":"w-remote"}"""),
                "assistant:1",
            )
        }
        val cancelRequest = withTimeout(2_000) {
            while (cancelCoordinator.pending.value == null) delay(5)
            cancelCoordinator.pending.value!!
        }
        assertTrue(cancelCoordinator.confirm(cancelRequest.id))
        val cancelled = parse(cancelPending.await())
        assertEquals("w-remote", cancelled["id"]!!.jsonPrimitive.content)
        assertEquals(listOf("node-2"), gateway.workerAbortNodes)
        assertEquals("node-2", workers.nodeIdFor("w-remote"))

        val steer = cancelTools.execute(
            ModelToolCall("steer-remote", "task", """{"action":"steer","workerId":"w-remote","message":"Focus"}"""),
            "assistant:1",
        )
        assertTrue(parse(steer).containsKey("id"))
        assertEquals(listOf("node-2"), gateway.workerSteerNodes)
    }
}
