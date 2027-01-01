package app.collab

import android.util.Base64
import androidx.lifecycle.ViewModelProvider
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import app.collab.db.TimelineMessageEntity
import app.collab.model.ModelToolCall
import app.collab.model.NodeConnection
import app.collab.model.NodeInfo
import app.collab.model.NodeProvider
import app.collab.model.ProjectReadRequest
import app.collab.model.WorkerSummary
import app.collab.model.toConnection
import app.collab.net.HttpDirectorGateway
import app.collab.net.ChannelNodeClient
import app.collab.net.NodeJson
import app.collab.net.NodeGateway
import app.collab.net.QrPayloadParser
import app.collab.net.WorkerPage
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.decodeFromJsonElement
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
 * Cross-integration against the real file-only Go Agent Node and deterministic fake provider via
 * `node/cmd/collab-node-fixture` over the sealed WebSocket channel. Runs only when the host passes
 * `-e fixtureReadyBase64 <json>`. No live provider credentials are used.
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
    fun pairingPollingSummariesCreateSteerAndRescanAgainstRealNode() {
        val descriptor = fixtureDescriptor()
        val qrPayload = descriptor.string("qrPayload")
        val nodeId = descriptor.string("nodeId")
        val nodeName = descriptor.string("nodeName")
        val projectId = descriptor.string("projectId")
        val projectRoot = descriptor.string("projectRoot")
        val tier = "good"
        val profileId = "good"
        val modelAlias = descriptor.string("modelAlias")
        assertTrue(descriptor["fakeProvider"]!!.jsonPrimitive.content.toBoolean())

        assertTrue(
            runBlocking {
                app.container.resetForTests(ChannelNodeClient.create(), HttpDirectorGateway.create())
            },
        )
        val viewModel = launch()
        runOnMain { viewModel.pairWithQr(qrPayload) }
        CollabTestSupport.waitFor("real QR pairing succeeded") {
            val state = viewModel.uiState.value
            if (state.pairingError != null) throw AssertionError("pairing failed: ${state.pairingError}")
            state.pairedNodes.isNotEmpty() && !state.pairing
        }
        val paired = viewModel.uiState.value.pairedNodes.first()
        assertEquals(1, viewModel.uiState.value.pairedNodes.size)
        assertEquals(nodeId, paired.nodeId)
        assertEquals(nodeName, paired.nodeName)
        assertEquals(QrPayloadParser.parse(qrPayload).endpoints, paired.endpoints)
        assertTrue(paired.endpoints.isNotEmpty())
        assertTrue(paired.endpoints.all { it.url.startsWith("ws://") })
        assertTrue(paired.deviceId.isNotBlank())
        assertTrue(paired.token.isNotBlank())
        assertNull("Node pairing must not become a local Director key", runBlocking { app.container.readApiKey() })

        // Projects, static built-in agents and node info arrive through the foreground poller.
        CollabTestSupport.waitFor("node info/projects/agents synced") {
            val state = viewModel.uiState.value
            state.nodeInfoByNode[nodeId]?.nodeId == nodeId &&
                state.projects.any { it.id == projectId } &&
                state.agents.any { it.id == profileId }
        }
        val stateAfterPair = viewModel.uiState.value
        val info: NodeInfo = requireNotNull(stateAfterPair.nodeInfoByNode[nodeId])
        assertEquals(nodeName, info.nodeName)
        assertTrue(info.version.isNotBlank())
        assertTrue(info.startedAt.isNotBlank())
        val project = stateAfterPair.projects.first { it.id == projectId }
        assertEquals(projectRoot, project.root)
        val agent = stateAfterPair.agents.first { it.id == profileId }
        assertEquals(modelAlias, agent.modelAlias)
        assertTrue(agent.modelName.isNotBlank())
        assertTrue(agent.modelId.isNotBlank())
        assertTrue(agent.effort.isNotBlank())
        assertEquals(
            "Node exposes the six child-agent tier/executor entries",
            setOf("small", "omp-small", "good", "omp-good", "slow", "omp-slow"),
            stateAfterPair.agents.map { it.id }.toSet(),
        )
        assertEquals(
            listOf("small", "omp-small", "good", "omp-good", "slow", "omp-slow"),
            stateAfterPair.agents.map { it.id },
        )
        assertFalse("designer must not be exposed as a built-in child agent", stateAfterPair.agents.any { it.id == "designer" })
        assertTrue(stateAfterPair.agents.all { it.tier.isNotBlank() && it.executor.isNotBlank() })

        val stores = app.container.stores!!
        val gateway = app.container.nodeGateway
        val connection: NodeConnection = paired.toConnection(paired.endpoints.first())
        val builtinDetail = runBlocking { gateway.getAgent(connection, "small") }
        assertEquals("small", builtinDetail.id)
        assertEquals("builtin", builtinDetail.executor)
        assertEquals("small", builtinDetail.tier)
        assertTrue(builtinDetail.prompt.isNotBlank())
        assertTrue(builtinDetail.tools.isNotEmpty())
        assertTrue(builtinDetail.contextWindow > 0)
        val ompDetail = runBlocking { gateway.getAgent(connection, "omp-small") }
        assertEquals("omp-small", ompDetail.id)
        assertEquals("omp", ompDetail.executor)
        assertEquals("smol", ompDetail.role)
        assertEquals("omp", ompDetail.provider)
        assertTrue(ompDetail.tools.isEmpty())
        assertEquals(0, ompDetail.contextWindow)

        // Read-only project read and providers endpoints on the real Node.
        val read = runBlocking {
            gateway.projectRead(
                connection,
                ProjectReadRequest(projectId = projectId, path = "README.md", offset = 0, limit = 200),
            )
        }
        assertTrue(read.toString().contains("Fixture Project"))
        val providers: List<NodeProvider> = runBlocking { gateway.getProviders(connection) }
        assertEquals(setOf("kimi-code", "opencode-go", "omp"), providers.map { it.id }.toSet())
        assertTrue(
            "fixture configures both key-based providers",
            providers.filter { it.id != "omp" }.all { it.configured },
        )
        assertFalse(providers.toString().contains("fake-fixture-key"))

        // Create a WAIT_STEER worker through the real Director tool + sealed channel client.
        val first = createWorkerViaTool(
            stores = stores,
            callId = "real_create_1",
            assistantId = "assistant:real:0",
            projectId = projectId,
            tier = tier,
            brief = "WAIT_STEER integration task",
        )
        assertTrue("create response must be summary-only: $first", first.status in setOf("queued", "running", "idle"))
        waitForWorker(first.id) { it.status == "running" }
        val steered = runBlocking {
            stores.tools.execute(
                ModelToolCall(
                    id = "real_steer_1",
                    name = "task_steer",
                    arguments = """{"workerId":"${first.id}","message":"use approach B"}""",
                ),
                "assistant:real:1",
            )
        }
        val steeredSummary = decodeSummary(steered)
        assertEquals(first.id, steeredSummary.id)
        assertEquals("created worker must be owned by the paired node", nodeId, stores.workers.nodeIdFor(first.id))
        waitForWorker(first.id) { it.status == "idle" }
        val completedFirst = requireNotNull(stores.workers.get(first.id))
        assertEquals("idle", completedFirst.status)
        assertTrue("elapsedMs populated by Node", completedFirst.elapsedMs >= 0)
        assertEquals("turn should advance after steer", 2, completedFirst.turn)
        val steeredObj = NodeJson.parseToJsonElement(steered).jsonObject
        assertFalse("summary JSON never has a result field", steeredObj.containsKey("result"))
        assertFalse("summary JSON never has a brief field", steeredObj.containsKey("brief"))
        assertFalse("summary JSON never has changedPaths", steeredObj.containsKey("changedPaths"))
        assertFalse("summary JSON never has top-level testEvidence", steeredObj.containsKey("testEvidence"))
        assertTrue("counts remain count-only", steeredObj["counts"]!!.jsonObject.keys.all { it in setOf("changedFiles", "testEvidence") })

        // A normal worker also terminates and exposes only summary statistics (no output content).
        val second = createWorkerViaTool(
            stores = stores,
            callId = "real_create_2",
            assistantId = "assistant:real:2",
            projectId = projectId,
            tier = tier,
            brief = "Normal integration task",
        )
        waitForWorker(second.id) { it.status == "idle" }
        val completedSecond = requireNonNull(stores.workers.get(second.id))
        assertTrue(completedSecond.turn >= 1)
        assertFalse(completedSecond.toString().contains("Result for:"))

        // In-memory order matches authoritative Node GET /v1/workers pagination order.
        val nodeOrder = runBlocking { fetchAllWorkers(gateway, connection).map { it.id } }
        assertEquals(listOf(first.id, second.id), nodeOrder)
        CollabTestSupport.waitFor("UI workers match authoritative Node order") {
            viewModel.uiState.value.workers.map { it.id } == nodeOrder
        }
        val firstPage = runBlocking { gateway.getWorkers(connection, limit = 1) }
        assertEquals(1, firstPage.workers.size)
        assertEquals(first.id, firstPage.workers.single().id)
        assertTrue(firstPage.nextCursor.isNotBlank())
        val secondPage = runBlocking { gateway.getWorkers(connection, after = firstPage.nextCursor, limit = 1) }
        assertEquals(second.id, secondPage.workers.single().id)

        // Same-node rescan verifies the existing token via GET /v1/node and never consumes the
        // already-used QR pairing code again or rotates credentials.
        runOnMain { viewModel.pairWithQr(qrPayload) }
        CollabTestSupport.waitFor("same-node rescan completed") {
            val state = viewModel.uiState.value
            !state.pairing && state.pairingError == null &&
                state.syncStatusByNode[nodeId]?.connected == true
        }
        val rescanned = viewModel.uiState.value.pairedNodes.first { it.nodeId == nodeId }
        assertEquals(paired.nodeId, rescanned.nodeId)
        assertEquals(paired.deviceId, rescanned.deviceId)
        assertEquals(paired.token, rescanned.token)
    }

    @Test
    fun localUnpairPreservesChatAndReadOnlyCachesAreClearedAgainstRealFixture() {
        val descriptor = fixtureDescriptor()
        val qrPayload = descriptor.string("qrPayload")
        assertTrue(
            runBlocking {
                app.container.resetForTests(ChannelNodeClient.create(), HttpDirectorGateway.create())
            },
        )
        val viewModel = launch()
        runOnMain { viewModel.pairWithQr(qrPayload) }
        CollabTestSupport.waitFor("paired") {
            val state = viewModel.uiState.value
            state.pairedNodes.isNotEmpty() && state.projects.isNotEmpty() && state.agents.isNotEmpty()
        }
        val stores = app.container.stores!!
        runBlocking {
            stores.database.timelineDao().upsert(
                TimelineMessageEntity(
                    id = "real-local-chat",
                    role = "user",
                    content = "Keep this local chat",
                    createdAt = 1,
                    status = "complete",
                ),
            )
        }
        CollabTestSupport.waitFor("timeline exposed in UI") {
            viewModel.uiState.value.timeline.any { it.content == "Keep this local chat" }
        }
        runOnMain { viewModel.unpair() }
        CollabTestSupport.waitFor("local unpair completed") {
            viewModel.uiState.value.pairedNodes.isEmpty() && viewModel.uiState.value.agents.isEmpty()
        }
        assertTrue(runBlocking { stores.cache.listPaired().isEmpty() })
        assertTrue(
            runBlocking {
                stores.cache.catalog.projectsByNode.value.isEmpty() &&
                    stores.cache.catalog.agentsByNode.value.isEmpty()
            },
        )
        assertTrue(runBlocking { stores.workers.snapshot().isEmpty() })
        assertEquals(
            "Keep this local chat",
            runBlocking { stores.database.timelineDao().getById("real-local-chat")?.content },
        )
        assertTrue(viewModel.uiState.value.timeline.any { it.content == "Keep this local chat" })
    }

    private fun launch(): CollabViewModel {
        val launched = ActivityScenario.launch(MainActivity::class.java)
        scenario = launched
        val ref = AtomicReference<CollabViewModel>()
        launched.onActivity { activity ->
            ref.set(ViewModelProvider(activity)[CollabViewModel::class.java])
        }
        val viewModel = requireNotNull(ref.get())
        CollabTestSupport.waitFor("ui loaded") { !viewModel.uiState.value.loading }
        return viewModel
    }

    private fun runOnMain(block: () -> Unit) {
        scenario!!.onActivity { block() }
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

    private fun JsonObject.string(key: String): String = this[key]!!.jsonPrimitive.content

    private fun decodeSummary(raw: String): WorkerSummary =
        NodeJson.decodeFromJsonElement(WorkerSummary.serializer(), NodeJson.parseToJsonElement(raw))

    private fun createWorkerViaTool(
        stores: AppStores,
        callId: String,
        assistantId: String,
        projectId: String,
        tier: String,
        brief: String,
    ): WorkerSummary {
        val args = org.json.JSONObject()
            .put("projectId", projectId)
            .put("tier", tier)
            .put("brief", brief)
            .toString()
        val raw = runBlocking {
            stores.tools.execute(
                ModelToolCall(id = callId, name = "task", arguments = args),
                assistantId,
            )
        }
        val summary = decodeSummary(raw)
        assertTrue("task failed: $raw", summary.id.isNotBlank())
        assertNotNull("task must merge the created worker into memory", stores.workers.get(summary.id))
        return summary
    }

    private suspend fun fetchAllWorkers(gateway: NodeGateway, connection: NodeConnection): List<WorkerSummary> {
        val result = ArrayList<WorkerSummary>()
        var after: String? = null
        val seen = HashSet<String>()
        while (true) {
            val page: WorkerPage = gateway.getWorkers(connection, after = after, limit = 200)
            result += page.workers
            val next = page.nextCursor.trim()
            if (next.isEmpty() || next == after || !seen.add(next)) return result
            after = next
        }
    }

    private fun waitForWorker(
        workerId: String,
        timeoutMs: Long = 25_000,
        condition: (WorkerSummary) -> Boolean,
    ) {
        val stores = app.container.stores ?: error("stores not ready")
        runBlocking {
            var last: WorkerSummary? = null
            withTimeout(timeoutMs) {
                while (true) {
                    val worker = stores.workers.get(workerId)
                    if (worker != null) {
                        last = worker
                        if (condition(worker)) return@withTimeout
                    }
                    delay(100)
                }
                @Suppress("UNREACHABLE_CODE")
                Unit
            }
            val current = last ?: stores.workers.get(workerId)
            assertNotNull("Worker $workerId was never in memory", current)
            assertTrue("Worker $workerId did not satisfy condition: $current", condition(requireNotNull(current)))
        }
    }

    private fun requireNonNull(value: WorkerSummary?): WorkerSummary {
        assertNotNull(value)
        return requireNotNull(value)
    }
}
