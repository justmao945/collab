package app.collab

import android.util.Base64
import androidx.lifecycle.ViewModelProvider
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import app.collab.model.ModelToolCall
import app.collab.model.NodeLimits
import app.collab.model.WorkerSnapshot
import java.io.File
import app.collab.net.HttpNodeClient
import app.collab.net.HttpDirectorGateway
import app.collab.net.NodeConnection
import app.collab.net.NodeJson
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith

/**
 * Cross-integration against the real native Go Agent Node + deterministic fake provider through the
 * native Go Agent Node fixture (`node/cmd/collab-node-fixture`). Runs only when the host passes
 * the fixture's ready descriptor via `-e fixtureReadyBase64 <base64-json>`. No live provider
 * credentials are used.
 */
@RunWith(AndroidJUnit4::class)
class RealNodeIntegrationTest {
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
    fun qrPairProjectsProfilesCreateSteerEventsAndOrderedSyncAgainstRealNode() {
        val descriptor = fixtureDescriptor()
        val origin = descriptor.string("origin")
        val qrPayload = descriptor.string("qrPayload")
        val projectId = descriptor.string("projectId")
        val profileId = descriptor.string("profileId")
        val modelAlias = descriptor.string("modelAlias")
        val nodeName = descriptor.string("nodeName")

        assertTrue(
            runBlocking {
                app.container.resetForTests(HttpNodeClient.create(), HttpDirectorGateway.create())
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
            state.pairedNode != null && !state.pairing
        }
        val paired = requireNotNull(viewModel.uiState.value.pairedNode)
        assertEquals(origin, paired.origin)
        assertTrue("real Agent Node fixture must use plain HTTP", paired.origin.startsWith("http://"))
        assertEquals(nodeName, paired.nodeName)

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
        val gateway = app.container.nodeGateway
        val connection = NodeConnection(
            origin = paired.origin,
            nodeName = paired.nodeName,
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

        // Cache order matches authoritative Agent Node GET /v1/workers order and UI order.
        val nodeWorkers = runBlocking { gateway.getWorkers(connection) }
        val nodeOrder = nodeWorkers.map { it.id }
        assertEquals(listOf(firstWorker.id, secondWorker.id), nodeOrder)
        val cachedOrder = runBlocking { stores.cache.getWorkers().map { it.id } }
        assertEquals(nodeOrder, cachedOrder)
        CollabTestSupport.waitFor("ui workers match authoritative order") {
            viewModel.uiState.value.workers.map { it.id } == nodeOrder
        }
        assertEquals("idle", nodeWorkers.first().status)
        assertEquals("done: use approach B", nodeWorkers.first().result)
        assertEquals("Result for: Normal integration task", nodeWorkers.last().result)
    }

    @Test
    fun nodeConfigSerializationRoundTripsAllLimitsAndProviderKeyAgainstRealFixture() {
        val descriptor = fixtureDescriptor()
        val origin = descriptor.string("origin")
        val qrPayload = descriptor.string("qrPayload")
        val projectId = descriptor.string("projectId")
        val projectRoot = descriptor.string("projectRoot")
        val modelAlias = descriptor.string("modelAlias")
        val fixtureNodeName = descriptor.string("nodeName")
        val fixtureListen = descriptor.string("listen")
        val fixtureDataDir = descriptor.string("dataDir")

        assertTrue(
            runBlocking {
                app.container.resetForTests(HttpNodeClient.create(), HttpDirectorGateway.create())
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

        launched.onActivity { viewModel.pairWithQr(qrPayload) }
        CollabTestSupport.waitFor("QR pairing succeeded") {
            val state = viewModel.uiState.value
            if (state.pairingError != null) {
                throw AssertionError("pairing failed: ${state.pairingError}")
            }
            state.pairedNode != null && !state.pairing
        }
        val paired = requireNotNull(viewModel.uiState.value.pairedNode)
        assertEquals(origin, paired.origin)
        assertEquals(fixtureNodeName, paired.nodeName)

        val initial = runBlocking { app.container.fetchNodeSettings().getOrThrow() }
        assertEquals(fixtureNodeName, initial.nodeName)
        assertEquals(origin, initial.publicOrigin)
        assertEquals(fixtureListen, initial.listen)
        assertEquals(fixtureDataDir, initial.dataDir)
        assertTrue("version should be populated", initial.version.isNotBlank())
        assertTrue("startedAt should be populated", initial.startedAt.isNotBlank())
        assertTrue("epoch should be populated", initial.epoch.isNotBlank())
        assertTrue("headSeq should be non-negative", initial.headSeq >= 0)
        assertTrue("revision should be positive", initial.revision >= 1)
        assertEquals(expectedFixtureLimits(), initial.limits)

        val updatedName = "Fixture Node Updated"
        val saved = runBlocking {
            app.container.saveNodeSettings(
                nodeName = updatedName,
                publicOrigin = initial.publicOrigin,
                limits = initial.limits,
                revision = initial.revision,
            ).getOrThrow()
        }
        assertEquals(updatedName, saved.nodeName)
        assertEquals(origin, saved.publicOrigin)
        assertEquals(initial.revision + 1, saved.revision)
        assertEquals(expectedFixtureLimits(), saved.limits)
        assertEquals(initial.limits, saved.limits)
        assertEquals(initial.version, saved.version)
        assertEquals(initial.listen, saved.listen)
        assertEquals(initial.dataDir, saved.dataDir)
        assertEquals(initial.startedAt, saved.startedAt)
        assertEquals(
            "nodeName update must update the paired cache",
            updatedName,
            runBlocking { app.container.stores!!.cache.getPaired()?.nodeName },
        )

        val afterUpdate = runBlocking { app.container.fetchNodeSettings().getOrThrow() }
        assertEquals(saved, afterUpdate)
        assertEquals(updatedName, afterUpdate.nodeName)
        assertEquals(expectedFixtureLimits(), afterUpdate.limits)

        val projects = runBlocking { app.container.fetchNodeProjects().getOrThrow() }
        val fixtureProject = projects.firstOrNull { it.id == projectId }
        assertNotNull("fixture project $projectId missing: $projects", fixtureProject)
        requireNotNull(fixtureProject)
        assertEquals("Fixture Project", fixtureProject.name)
        assertEquals(projectRoot, fixtureProject.root)
        assertEquals(2, fixtureProject.maxWorkers)
        assertEquals(0, fixtureProject.activeWorkers)
        assertTrue("project revision should be positive", fixtureProject.revision >= 1)

        val models = runBlocking { app.container.fetchNodeModels().getOrThrow() }
        val defaultModel = models.firstOrNull { it.alias == modelAlias }
        assertNotNull("fixture model $modelAlias missing: $models", defaultModel)
        requireNotNull(defaultModel)
        assertEquals("DeepSeek V4.1 Flash", defaultModel.name)
        assertEquals("opencode-go", defaultModel.provider)
        assertEquals("deepseek-v4.1-flash", defaultModel.modelId)
        assertEquals(listOf("low", "high", "max"), defaultModel.efforts)
        assertEquals("max", defaultModel.defaultEffort)
        assertTrue("model revision should be positive", defaultModel.revision >= 1)
        assertTrue(models.any { it.alias == "k3.1-pro" })

        val providers = runBlocking { app.container.fetchNodeProviders().getOrThrow() }
        assertEquals(setOf("kimi-code", "opencode-go"), providers.map { it.id }.toSet())
        assertTrue("fixture providers should start unconfigured: $providers", providers.none { it.configured })
        assertEquals("Kimi Code", providers.first { it.id == "kimi-code" }.name)
        assertEquals("OpenCode Go", providers.first { it.id == "opencode-go" }.name)

        // Synthetic key only; no worker/provider request is made. It must never be stored locally.
        val syntheticKey = "synthetic-fixture-provider-key-2026-12-26"
        val configured = runBlocking {
            app.container.setNodeProviderKey("opencode-go", syntheticKey).getOrThrow()
        }
        assertEquals("opencode-go", configured.id)
        assertEquals("OpenCode Go", configured.name)
        assertTrue(configured.configured)
        assertFalse(configured.toString().contains(syntheticKey))
        val afterKeySave = runBlocking { app.container.fetchNodeProviders().getOrThrow() }
        assertTrue(afterKeySave.first { it.id == "opencode-go" }.configured)
        assertFalse(afterKeySave.first { it.id == "kimi-code" }.configured)

        assertNull("provider key must not become the Director key", runBlocking { app.container.readApiKey() })
        val localSettings = runBlocking {
            app.container.stores!!.database.settingsDao().observeAll().first()
        }
        assertTrue(
            "synthetic provider key must not be persisted in local settings",
            localSettings.none { it.key.contains(syntheticKey) || it.value.contains(syntheticKey) },
        )
        assertFalse(
            "synthetic provider key must not survive in UI state",
            viewModel.uiState.value.toString().contains(syntheticKey),
        )
        assertFalse(
            "synthetic provider key must not be persisted in app files",
            appLocalFilesContain(syntheticKey),
        )

        val cleared = runBlocking {
            app.container.clearNodeProviderKey("opencode-go").getOrThrow()
        }
        assertEquals("opencode-go", cleared.id)
        assertFalse(cleared.configured)
        val afterClear = runBlocking { app.container.fetchNodeProviders().getOrThrow() }
        assertTrue("clearing key should leave all providers unconfigured: $afterClear", afterClear.none { it.configured })
        assertFalse(appLocalFilesContain(syntheticKey))
    }

    private fun fixtureDescriptor(): JsonObject {
        val encoded = InstrumentationRegistry.getArguments().getString("fixtureReadyBase64")
        assumeTrue(
            "fixtureReadyBase64 instrumentation argument is required for the real Agent Node test",
            !encoded.isNullOrBlank(),
        )
        return NodeJson.parseToJsonElement(
            String(Base64.decode(encoded, Base64.DEFAULT), Charsets.UTF_8),
        ).jsonObject
    }

    private fun expectedFixtureLimits(): NodeLimits = NodeLimits(
        maxActiveWorkers = 16,
        maxRequestBytes = 1_048_576,
        maxBriefBytes = 65_536,
        maxMessageBytes = 16_384,
        maxPromptBytes = 65_536,
        maxReadBytes = 262_144,
        maxReadLines = 2000,
        maxReadFileBytes = 4_194_304,
        maxDirectoryEntries = 1000,
        eventRetention = 200,
        eventReplayLimit = 100,
        pairingCodeTTLSeconds = 900,
        toolTimeoutSeconds = 10,
        abortGraceSeconds = 5,
        logRetention = 2000,
        maxDevices = 200,
        maxProfiles = 200,
    )

    private fun appLocalFilesContain(secret: String): Boolean {
        val needle = secret.toByteArray(Charsets.UTF_8)
        fun scan(file: File): Boolean {
            if (!file.exists()) return false
            if (file.isDirectory) return file.listFiles()?.any { scan(it) } == true
            if (!file.isFile || file.length() <= 0L || file.length() > 16L * 1024 * 1024) return false
            val bytes = runCatching { file.readBytes() }.getOrNull() ?: return false
            if (bytes.size < needle.size) return false
            outer@ for (index in 0..bytes.size - needle.size) {
                for (offset in needle.indices) {
                    if (bytes[index + offset] != needle[offset]) continue@outer
                }
                return true
            }
            return false
        }
        return scan(File(app.applicationInfo.dataDir))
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
        val obj = NodeJson.parseToJsonElement(raw).jsonObject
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
