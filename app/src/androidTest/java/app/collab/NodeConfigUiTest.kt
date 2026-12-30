package app.collab

import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createEmptyComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.lifecycle.ViewModelProvider
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import app.collab.db.TimelineMessageEntity
import app.collab.model.NodeAgent
import app.collab.model.NodeAgentDetail
import app.collab.model.NodeAgentTool
import app.collab.model.NodeEndpoint
import app.collab.model.NodeInfo
import app.collab.model.ProjectInfo
import app.collab.model.WorkerSummary
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class NodeConfigUiTest {
    @get:Rule
    val composeRule = createEmptyComposeRule()

    private lateinit var app: CollabApplication
    private var scenario: ActivityScenario<MainActivity>? = null

    private val agent = NodeAgent(
        id = "task",
        name = "Task",
        description = "Implementation",
        provider = "kimi-code",
        modelAlias = "k3.1-pro",
        modelName = "Kimi K3.1 Pro",
        modelId = "k3.1-pro",
        effort = "high",
        revision = 2,
    )
    private val project = ProjectInfo(id = "fixture", name = "Fixture", root = "/work", activeWorkers = 0)
    private val worker = WorkerSummary(
        id = "w1",
        name = "Builder",
        projectId = "fixture",
        projectName = "Fixture",
        profileId = "task",
        profileName = "Task",
        modelAlias = "k3.1-pro",
        modelName = "Kimi K3.1 Pro",
        effort = "high",
        status = "idle",
        elapsedMs = 1000,
    )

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
    fun pairedNodeScreenIsReadOnlyShowsIdentityAndUnpairsLocally() {
        val gateway = configuredGateway()
        assertTrue(runBlocking { app.container.resetForTests(gateway, FakeUiKimiGateway()) })
        runBlocking {
            val stores = app.container.stores!!
            stores.cache.savePaired(CollabTestSupport.pairedNode())
            stores.database.timelineDao().upsert(
                TimelineMessageEntity(
                    id = "keep-local-chat",
                    role = "user",
                    content = "Local chat survives unpair",
                    createdAt = 1,
                    status = "complete",
                ),
            )
        }
        val viewModel = launch()
        CollabTestSupport.waitFor("sync loaded node info and caches") {
            val state = viewModel.uiState.value
            state.nodeInfoByNode[CollabTestSupport.TEST_NODE_ID] != null &&
                state.projects.isNotEmpty() && state.agents.isNotEmpty() &&
                state.workers.isNotEmpty()
        }
        runOnMain { viewModel.navigate(AppRoute.Node) }
        waitForTag("settings_node_screen")
        waitForText("Capabilities")
        waitForText("Test Node")
        waitForText("ID: ${CollabTestSupport.TEST_NODE_ID.take(8)}")
        waitForText("Endpoints: lan: ${CollabTestSupport.TEST_ENDPOINT.url}")
        waitForTag("node_path_${CollabTestSupport.TEST_NODE_ID}")
        assertTrue(
            "Sync now must not exist in Capabilities",
            composeRule.onAllNodesWithTag("node_sync_button").fetchSemanticsNodes().isEmpty(),
        )
        assertTrue(
            "Capabilities must not display a child-agent catalog, count, or detail entry",
            listOf("child_agent_row_task", "capabilities_agents_empty").all { tag ->
                composeRule.onAllNodesWithTag(tag).fetchSemanticsNodes().isEmpty()
            } &&
                composeRule.onAllNodesWithText("General Worker").fetchSemanticsNodes().isEmpty() &&
                composeRule.onAllNodesWithText("Task").fetchSemanticsNodes().isEmpty() &&
                composeRule.onAllNodesWithText("child agents", substring = true).fetchSemanticsNodes().isEmpty(),
        )
        composeRule.onNodeWithTag("node_rescan_${CollabTestSupport.TEST_NODE_ID}").assertIsDisplayed()
        composeRule.onNodeWithTag("node_unpair_${CollabTestSupport.TEST_NODE_ID}").performScrollTo().assertIsDisplayed()

        assertTrue(
            "Node configuration editors and subpages are removed",
            listOf(
                "node_projects_row", "node_models_row", "node_providers_row",
                "node_config_row", "node_devices_row", "node_logs_row",
            ).all { tag -> composeRule.onAllNodesWithTag(tag).fetchSemanticsNodes().isEmpty() },
        )
        assertTrue(
            "desktop config.json guidance is shown instead of mobile key entry",
            composeRule.onAllNodesWithText("desktop config.json", substring = true)
                .fetchSemanticsNodes().isNotEmpty(),
        )

        // Unpair is local-only: no network mutation, remote caches cleared, local chat preserved.
        val callsBeforeUnpair = gateway.calls.size
        composeRule.onNodeWithTag("node_unpair_${CollabTestSupport.TEST_NODE_ID}").performScrollTo().performClick()
        waitForTag("node_unpair_confirm")
        composeRule.onNodeWithTag("node_unpair_confirm").performClick()
        CollabTestSupport.waitFor("local unpair completed") {
            viewModel.uiState.value.pairedNodes.isEmpty() && viewModel.uiState.value.workers.isEmpty()
        }
        composeRule.waitForIdle()
        assertTrue(runBlocking { app.container.stores!!.cache.listPaired().isEmpty() })
        assertTrue(runBlocking { app.container.stores!!.cache.catalog.projectsByNode.value.isEmpty() })
        assertTrue(runBlocking { app.container.stores!!.cache.catalog.agentsByNode.value.isEmpty() })
        assertTrue(runBlocking { app.container.stores!!.workers.snapshot().isEmpty() })
        assertTrue(
            "unpair must not call any Node network operation",
            gateway.calls.size == callsBeforeUnpair,
        )
        assertTrue(
            "local chat timeline is preserved",
            viewModel.uiState.value.timeline.any { it.content == "Local chat survives unpair" },
        )
        assertNotNull(runBlocking { app.container.stores!!.database.timelineDao().getById("keep-local-chat") })
        waitForText("Not paired")
        composeRule.onNodeWithTag("node_pair_button").assertIsDisplayed()
        composeRule.onNodeWithText("Add Agent Node").assertIsDisplayed()
    }

    @Test
    fun unpairedCapabilitiesOffersAddNodeFlowOnly() {
        val gateway = configuredGateway()
        assertTrue(runBlocking { app.container.resetForTests(gateway, FakeUiKimiGateway()) })
        val viewModel = launch()
        runOnMain { viewModel.navigate(AppRoute.Node) }
        waitForTag("settings_node_screen")
        waitForText("Capabilities")
        waitForText("Not paired")
        composeRule.onNodeWithTag("node_pair_button").assertIsDisplayed()
        composeRule.onNodeWithText("Add Agent Node").assertIsDisplayed()
        assertTrue(
            "Paired-only actions must stay hidden while unpaired",
            composeRule.onAllNodesWithTag("node_rescan_${CollabTestSupport.TEST_NODE_ID}").fetchSemanticsNodes().isEmpty() &&
                composeRule.onAllNodesWithTag("node_unpair_${CollabTestSupport.TEST_NODE_ID}").fetchSemanticsNodes().isEmpty() &&
                composeRule.onAllNodesWithTag("node_sync_button").fetchSemanticsNodes().isEmpty(),
        )
        assertTrue(
            "The Add Agent Node pairing action must not render a child-agent catalog or count",
            listOf("child_agent_row_task", "capabilities_agents_empty").all { tag ->
                composeRule.onAllNodesWithTag(tag).fetchSemanticsNodes().isEmpty()
            } &&
                composeRule.onAllNodesWithText("General Worker").fetchSemanticsNodes().isEmpty() &&
                composeRule.onAllNodesWithText("Task").fetchSemanticsNodes().isEmpty(),
        )
        assertTrue(
            "No Agent Node config editors may be introduced",
            listOf(
                "node_projects_row", "node_models_row", "node_providers_row",
                "node_config_row", "node_devices_row", "node_logs_row",
            ).all { tag -> composeRule.onAllNodesWithTag(tag).fetchSemanticsNodes().isEmpty() },
        )
        composeRule.onNodeWithTag("node_pair_button").performClick()
        CollabTestSupport.waitFor("Add Agent Node starts QR pairing") {
            viewModel.uiState.value.route == AppRoute.PairScanner
        }
        waitForTag("pair_scanner_screen")
    }

    @Test
    fun childAgentDetailBackReturnsToEntryOriginAndPreservesDetailChain() {
        val gateway = configuredGateway()
        assertTrue(runBlocking { app.container.resetForTests(gateway, FakeUiKimiGateway()) })
        runBlocking { app.container.stores!!.cache.savePaired(CollabTestSupport.pairedNode()) }
        val viewModel = launch()

        runOnMain { viewModel.navigate(AppRoute.Node) }
        waitForTag("settings_node_screen")
        assertTrue(
            "Capabilities has no child-agent detail entry",
            composeRule.onAllNodesWithTag("child_agent_row_task").fetchSemanticsNodes().isEmpty(),
        )
        // Generic saved-origin handling still restores an already-open detail to Node.
        runOnMain { viewModel.navigate(AppRoute.ChildAgentDetail("task", CollabTestSupport.TEST_NODE_ID)) }
        waitForTag("settings_child_agent_detail_screen")

        // Opening another detail from detail must preserve the original Capabilities origin.
        runOnMain { viewModel.navigate(AppRoute.ChildAgentDetail("second", CollabTestSupport.TEST_NODE_ID)) }
        CollabTestSupport.waitFor("second detail route active") {
            viewModel.uiState.value.route == AppRoute.ChildAgentDetail("second", CollabTestSupport.TEST_NODE_ID)
        }
        runOnMain { viewModel.back() }
        CollabTestSupport.waitFor("detail back returns to Capabilities") {
            viewModel.uiState.value.route == AppRoute.Node
        }
        waitForTag("settings_node_screen")

        runOnMain { viewModel.navigate(AppRoute.ChildAgents) }
        waitForTag("settings_child_agents_screen")
        runOnMain { viewModel.navigate(AppRoute.ChildAgentDetail("task", CollabTestSupport.TEST_NODE_ID)) }
        waitForTag("settings_child_agent_detail_screen")
        runOnMain { viewModel.navigate(AppRoute.ChildAgentDetail("second", CollabTestSupport.TEST_NODE_ID)) }
        CollabTestSupport.waitFor("second detail route active from child list") {
            viewModel.uiState.value.route == AppRoute.ChildAgentDetail("second", CollabTestSupport.TEST_NODE_ID)
        }
        runOnMain { viewModel.back() }
        CollabTestSupport.waitFor("detail back returns to child agents list") {
            viewModel.uiState.value.route == AppRoute.ChildAgents
        }
        waitForTag("settings_child_agents_screen")
    }

    @Test
    fun rescanningSameNodeUpdatesOriginWithoutRepairingOrClearingChat() {
        val gateway = configuredGateway()
        assertTrue(runBlocking { app.container.resetForTests(gateway, FakeUiKimiGateway()) })
        runBlocking {
            val stores = app.container.stores!!
            stores.cache.savePaired(CollabTestSupport.pairedNode())
            stores.cache.catalog.replace(CollabTestSupport.TEST_NODE_ID, listOf(project), listOf(agent))
            stores.database.timelineDao().upsert(
                TimelineMessageEntity(
                    id = "keep-rescan-chat",
                    role = "user",
                    content = "Local chat survives rescan",
                    createdAt = 1,
                    status = "complete",
                ),
            )
        }
        val viewModel = launch()
        CollabTestSupport.waitFor("initial sync loaded") {
            viewModel.uiState.value.nodeInfoByNode[CollabTestSupport.TEST_NODE_ID] != null &&
                viewModel.uiState.value.agents.isNotEmpty()
        }
        gateway.nodeInfo = NodeInfo(
            nodeId = CollabTestSupport.TEST_NODE_ID,
            nodeName = "Renamed Node",
            version = "0.2.1",
            startedAt = "2026-01-02T00:00:00Z",
        )
        val newEndpoint = NodeEndpoint(NodeEndpoint.TYPE_LAN, "ws://10.0.2.3:7443")
        val qr = CollabTestSupport.qrPayload(
            nodeId = CollabTestSupport.TEST_NODE_ID,
            name = "Renamed Node",
            code = "fresh-one-time",
            endpoints = listOf(newEndpoint),
        )
        runOnMain { viewModel.pairWithQr(qr) }
        CollabTestSupport.waitFor("same-node endpoint update applied") {
            val state = viewModel.uiState.value
            val node = state.pairedNodes.firstOrNull { it.nodeId == CollabTestSupport.TEST_NODE_ID }
            !state.pairing && node?.endpoints?.contains(newEndpoint) == true &&
                node.nodeName == "Renamed Node" && state.pairingError == null
        }
        val paired = viewModel.uiState.value.pairedNodes.first { it.nodeId == CollabTestSupport.TEST_NODE_ID }
        assertEquals(CollabTestSupport.TEST_DEVICE_ID, paired.deviceId)
        assertEquals(CollabTestSupport.TEST_TOKEN, paired.token)
        assertTrue(
            "same-node rescan must not POST /v1/pair",
            gateway.calls.none { it.startsWith("pair:") },
        )
        assertTrue(
            "same-node rescan verifies the new address with GET /v1/node",
            gateway.calls.any { it == "getNode:${CollabTestSupport.TEST_NODE_ID}" },
        )
        assertTrue(
            "same nodeId+deviceId keeps read-only caches",
            runBlocking {
                app.container.stores!!.cache.catalog.projects(CollabTestSupport.TEST_NODE_ID).isNotEmpty()
            },
        )
        assertNotNull(runBlocking { app.container.stores!!.database.timelineDao().getById("keep-rescan-chat") })
    }

    @Test
    fun pairingWithQrStoresNodeIdAndRejectsLegacyPayload() {
        val gateway = configuredGateway()
        assertTrue(runBlocking { app.container.resetForTests(gateway, FakeUiKimiGateway()) })
        val viewModel = launch()
        val legacyQr = """{"v":1,"nodeId":"${CollabTestSupport.TEST_NODE_ID}","origin":"http://10.0.2.2:7443","code":"old","name":"Test Node"}"""
        runOnMain { viewModel.pairWithQr(legacyQr) }
        CollabTestSupport.waitFor("legacy QR rejected") {
            viewModel.uiState.value.pairingError != null && !viewModel.uiState.value.pairing
        }
        assertTrue(viewModel.uiState.value.pairedNodes.isEmpty())
        assertTrue(gateway.calls.isEmpty())
        assertTrue(
            "invalid QR is rejected before network",
            composeRule.onAllNodesWithText("not a valid collab pairing QR code", substring = true)
                .fetchSemanticsNodes().isEmpty(),
        )

        val qr = CollabTestSupport.qrPayload()
        runOnMain { viewModel.pairWithQr(qr) }
        CollabTestSupport.waitFor("pairing completed") {
            viewModel.uiState.value.pairedNodes.isNotEmpty() && !viewModel.uiState.value.pairing
        }
        val paired = viewModel.uiState.value.pairedNodes.first()
        assertEquals(CollabTestSupport.TEST_NODE_ID, paired.nodeId)
        assertEquals(CollabTestSupport.TEST_DEVICE_ID, paired.deviceId)
        assertTrue(gateway.calls.any { it.startsWith("pair:${CollabTestSupport.TEST_NODE_ID}:") })
        assertEquals(
            CollabTestSupport.TEST_NODE_ID,
            runBlocking {
                app.container.stores!!.cache.getPaired(CollabTestSupport.TEST_NODE_ID)?.nodeId
            },
        )
    }

    private fun configuredGateway() = FakeUiNodeGateway().apply {
        projects = listOf(project)
        agents = listOf(agent)
        agentDetails = mapOf(
            "task" to NodeAgentDetail(
                id = "task",
                name = "Task",
                description = "Implementation",
                provider = "kimi-code",
                modelAlias = "k3.1-pro",
                modelName = "Kimi K3.1 Pro",
                modelId = "k3.1-pro",
                effort = "high",
                revision = 2,
                contextWindow = 1_000_000,
                contextThresholdPercent = 50,
                prompt = "Read-only child prompt",
                tools = listOf(NodeAgentTool("read", "Read files")),
            ),
        )
        workers = listOf(worker)
        nodeInfo = NodeInfo(
            nodeId = CollabTestSupport.TEST_NODE_ID,
            nodeName = "Test Node",
            version = "0.2.0",
            startedAt = "2026-01-01T00:00:00Z",
        )
    }

    private fun launch(): CollabViewModel {
        val launched = ActivityScenario.launch(MainActivity::class.java)
        scenario = launched
        val ref = java.util.concurrent.atomic.AtomicReference<CollabViewModel>()
        launched.onActivity { activity ->
            ref.set(ViewModelProvider(activity)[CollabViewModel::class.java])
        }
        val viewModel = requireNotNull(ref.get())
        CollabTestSupport.waitFor("ui loaded") { !viewModel.uiState.value.loading }
        composeRule.waitForIdle()
        return viewModel
    }

    private fun runOnMain(block: () -> Unit) {
        scenario!!.onActivity { block() }
    }

    private fun waitForTag(tag: String) {
        composeRule.waitUntil(10_000) {
            composeRule.onAllNodesWithTag(tag).fetchSemanticsNodes().isNotEmpty()
        }
        composeRule.waitForIdle()
    }

    private fun waitForText(text: String, substring: Boolean = false) {
        composeRule.waitUntil(10_000) {
            composeRule.onAllNodesWithText(text, substring = substring, useUnmergedTree = true)
                .fetchSemanticsNodes().isNotEmpty()
        }
        composeRule.waitForIdle()
    }
}
