package app.collab

import android.util.Base64
import androidx.lifecycle.ViewModelProvider
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import app.collab.model.ModelToolCall
import app.collab.model.WorkerSnapshot
import app.collab.net.HttpServerClient
import app.collab.net.KimiClient
import app.collab.net.ServerConnection
import app.collab.net.ServerJson
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith

/**
 * Cross-integration against the real Go collab-server + deterministic fake provider through the
 * native Go Agent fixture (`server/cmd/collab-emulator-fixture`). Runs only when the host passes
 * the fixture's ready descriptor via `-e fixtureReadyBase64 <base64-json>`. No live provider
 * credentials are used.
 */
@RunWith(AndroidJUnit4::class)
class RealServerIntegrationTest {
    private lateinit var app: CollabApplication
    private var scenario: ActivityScenario<MainActivity>? = null

    @Before
    fun setUp() {
        app = CollabTestSupport.app()
        CollabTestSupport.grantPermissions()
    }

    @After
    fun tearDown() {
        runCatching { scenario?.close() }
        scenario = null
        runBlocking { app.container.closeForTests() }
    }

    @Test
    fun qrPairProjectsProfilesCreateSteerEventsAndOrderedSyncAgainstRealServer() {
        val encoded = InstrumentationRegistry.getArguments().getString("fixtureReadyBase64")
        assumeTrue(
            "fixtureReadyBase64 instrumentation argument is required for the real-server test",
            !encoded.isNullOrBlank(),
        )
        val descriptor = ServerJson.parseToJsonElement(
            String(Base64.decode(encoded, Base64.DEFAULT), Charsets.UTF_8),
        ).jsonObject
        val origin = descriptor.string("origin")
        val qrPayload = descriptor.string("qrPayload")
        val projectId = descriptor.string("projectId")
        val profileId = descriptor.string("profileId")
        val modelAlias = descriptor.string("modelAlias")
        val serverName = descriptor.string("serverName")

        assertTrue(
            runBlocking {
                app.container.resetForTests(HttpServerClient.create(), KimiClient.create())
            },
        )

        val launched = ActivityScenario.launch(MainActivity::class.java)
        scenario = launched
        val viewModelRef = java.util.concurrent.atomic.AtomicReference<CollabViewModel>()
        launched.onActivity { activity ->
            viewModelRef.set(ViewModelProvider(activity)[CollabViewModel::class.java])
        }
        val viewModel = requireNotNull(viewModelRef.get())
        CollabTestSupport.waitFor("ui loaded") { !viewModel.uiState.value.loading }

        // Exact QR payload path used by the scanner (no mocked network or mocked trust).
        launched.onActivity { viewModel.pairWithQr(qrPayload) }
        CollabTestSupport.waitFor("QR pairing succeeded") {
            val state = viewModel.uiState.value
            if (state.pairingError != null) {
                throw AssertionError("pairing failed: ${state.pairingError}")
            }
            state.pairedServer != null && !state.pairing
        }
        val paired = requireNotNull(viewModel.uiState.value.pairedServer)
        assertEquals(origin, paired.origin)
        assertTrue("real server fixture must use plain HTTP", paired.origin.startsWith("http://"))
        assertEquals(serverName, paired.serverName)

        // Projects and profiles arrive through the authenticated plaintext HTTP sync path.
        CollabTestSupport.waitFor("projects/profiles synced") {
            val state = viewModel.uiState.value
            state.projects.any { it.id == projectId } && state.profiles.any { it.id == profileId }
        }
        val stateAfterPair = viewModel.uiState.value
        val project = stateAfterPair.projects.first { it.id == projectId }
        assertEquals("Fixture Project", project.name)
        val profile = stateAfterPair.profiles.first { it.id == profileId }
        assertEquals("General Worker", profile.name)

        val stores = app.container.stores!!
        val gateway = app.container.serverGateway
        val connection = ServerConnection(
            origin = paired.origin,
            serverName = paired.serverName,
            deviceId = paired.deviceId,
            token = paired.token,
        )

        // Create a WAIT_STEER worker through the Director's real allowlisted tool + client.
        val firstWorker = createWorkerViaTool(
            stores = stores,
            callId = "real_create_1",
            assistantId = "assistant:real:0",
            projectId = projectId,
            profileId = profileId,
            modelAlias = modelAlias,
            brief = "WAIT_STEER integration task",
        )
        waitForWorker(stores.cache::getWorker, firstWorker.id) { it.status == "running" }

        val steerResult = runBlocking {
            stores.tools.execute(
                ModelToolCall(
                    id = "real_steer_1",
                    name = "task_steer",
                    arguments = buildString {
                        append("""{"workerId":""")
                        append(org.json.JSONObject.quote(firstWorker.id))
                        append(""","message":"use approach B"}""")
                    },
                ),
                "assistant:real:1",
            )
        }
        assertTrue("steer should return a worker snapshot: $steerResult", steerResult.contains(firstWorker.id))

        val completedFirst = waitForWorker(stores.cache::getWorker, firstWorker.id) {
            it.status == "idle" && it.result == "done: use approach B"
        }
        assertEquals("idle", completedFirst.status)
        assertEquals("done: use approach B", completedFirst.result)

        // Verify accepted/applied native steer events were delivered in order with durable seq.
        val cursor = runBlocking { stores.cache.getSyncCursor() }
        assertNotNull("sync cursor epoch after events", cursor.epoch)
        val eventsEnvelope = runBlocking {
            gateway.getEvents(
                connection = connection,
                afterSeq = 0,
                epoch = cursor.epoch,
                limit = 100,
            )
        }
        val eventObjects = (eventsEnvelope["events"] as? JsonArray)?.map { it.jsonObject }.orEmpty()
        assertTrue("events should replay contiguously from seq 1: $eventsEnvelope", eventObjects.isNotEmpty())
        val seqs = eventObjects.map { it["seq"]!!.jsonPrimitive.content.toLong() }
        assertEquals(seqs.sorted(), seqs)
        val firstWorkerEvents = eventObjects.filter {
            it["workerId"]?.jsonPrimitive?.content == firstWorker.id
        }
        val acceptedIndex = firstWorkerEvents.indexOfFirst {
            it["type"]!!.jsonPrimitive.content == "worker.steer_accepted"
        }
        val appliedIndex = firstWorkerEvents.indexOfFirst {
            it["type"]!!.jsonPrimitive.content == "worker.steer_applied"
        }
        assertTrue("worker.steer_accepted event missing: $firstWorkerEvents", acceptedIndex >= 0)
        assertTrue("worker.steer_applied event missing: $firstWorkerEvents", appliedIndex >= 0)
        assertTrue(
            "steer_applied must follow steer_accepted",
            appliedIndex > acceptedIndex,
        )
        val acceptedData = firstWorkerEvents[acceptedIndex]["data"]!!.jsonObject
        val appliedData = firstWorkerEvents[appliedIndex]["data"]!!.jsonObject
        assertEquals("use approach B", acceptedData["message"]!!.jsonPrimitive.content)
        assertEquals("use approach B", appliedData["message"]!!.jsonPrimitive.content)
        assertEquals(
            acceptedData["requestId"]!!.jsonPrimitive.content,
            appliedData["requestId"]!!.jsonPrimitive.content,
        )

        // Create a second, normal worker and wait for its final result.
        val secondWorker = createWorkerViaTool(
            stores = stores,
            callId = "real_create_2",
            assistantId = "assistant:real:2",
            projectId = projectId,
            profileId = profileId,
            modelAlias = modelAlias,
            brief = "Normal integration task",
        )
        val completedSecond = waitForWorker(stores.cache::getWorker, secondWorker.id) {
            it.status == "idle" && it.result == "Result for: Normal integration task"
        }
        assertEquals("Result for: Normal integration task", completedSecond.result)

        // Cache order matches authoritative server GET /v1/workers order and UI order.
        val serverWorkers = runBlocking { gateway.getWorkers(connection) }
        val serverOrder = serverWorkers.map { it.id }
        assertEquals(listOf(firstWorker.id, secondWorker.id), serverOrder)
        val cachedOrder = runBlocking { stores.cache.getWorkers().map { it.id } }
        assertEquals(serverOrder, cachedOrder)
        CollabTestSupport.waitFor("ui workers match authoritative order") {
            viewModel.uiState.value.workers.map { it.id } == serverOrder
        }
        assertEquals("idle", serverWorkers.first().status)
        assertEquals("done: use approach B", serverWorkers.first().result)
        assertEquals("Result for: Normal integration task", serverWorkers.last().result)
    }

    private fun createWorkerViaTool(
        stores: AppStores,
        callId: String,
        assistantId: String,
        projectId: String,
        profileId: String,
        modelAlias: String,
        brief: String,
    ): WorkerSnapshot {
        val args = org.json.JSONObject()
            .put("projectId", projectId)
            .put("profileId", profileId)
            .put("modelAlias", modelAlias)
            .put("brief", brief)
            .toString()
        val raw = runBlocking {
            stores.tools.execute(
                ModelToolCall(id = callId, name = "delegate_task", arguments = args),
                assistantId,
            )
        }
        val obj = ServerJson.parseToJsonElement(raw).jsonObject
        assertTrue(
            "delegate_task failed: $raw",
            obj.containsKey("id") && obj.containsKey("status") && obj["status"]!!.jsonPrimitive.content.isNotBlank(),
        )
        val id = obj["id"]!!.jsonPrimitive.content
        val snapshot = runBlocking { stores.cache.getWorker(id) }
        assertNotNull("delegate_task must cache or return worker $id: $raw", snapshot)
        return snapshot!!
    }

    private fun waitForWorker(
        loader: suspend (String) -> WorkerSnapshot?,
        workerId: String,
        timeoutMs: Long = 20_000,
        condition: (WorkerSnapshot) -> Boolean,
    ): WorkerSnapshot = runBlocking {
        var last: WorkerSnapshot? = null
        withTimeout(timeoutMs) {
            while (true) {
                val worker = loader(workerId)
                if (worker != null) {
                    last = worker
                    if (condition(worker)) return@withTimeout
                }
                delay(100)
            }
            @Suppress("UNREACHABLE_CODE")
            Unit
        }
        requireNotNull(last) { "Worker $workerId was never cached" }
    }

    private fun JsonObject.string(key: String): String =
        this[key]!!.jsonPrimitive.content
}
