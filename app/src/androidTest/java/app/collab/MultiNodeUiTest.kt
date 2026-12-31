package app.collab

import android.graphics.Bitmap
import android.os.SystemClock
import android.util.Base64
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.test.assertCountEquals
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
import androidx.test.platform.app.InstrumentationRegistry
import app.collab.model.ModelToolCall
import app.collab.net.ChannelNodeClient
import app.collab.net.NodeJson
import java.io.File
import java.io.FileOutputStream
import kotlin.math.abs
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/**
 * Two real fixture Nodes + optional relay fixture exercise the C2 multi-node UI end to end.
 * Host passes base64 ready descriptors as instrumentation arguments; no production backdoor exists.
 */
@RunWith(AndroidJUnit4::class)
class MultiNodeUiTest {
    @get:Rule
    val composeRule = createEmptyComposeRule()

    private lateinit var app: CollabApplication
    private var scenario: ActivityScenario<MainActivity>? = null
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    @Before
    fun setUp() {
        app = CollabTestSupport.app()
        CollabTestSupport.grantPermissions()
    }

    @After
    fun tearDown() {
        scope.cancel()
        runCatching { scenario?.close() }
        scenario = null
        runBlocking { app.container.closeForTests() }
    }

    @Test
    fun twoFixtureNodesPairingListPickerTasksChatAndScreenshots() {
        val first = descriptor("fixtureReadyBase64")
        val second = descriptor("secondReadyBase64")
        assumeTrue("fixtureReadyBase64 and secondReadyBase64 are required", first != null && second != null)
        val d1 = requireNotNull(first)
        val d2 = requireNotNull(second)
        val node1Id = d1.string("nodeId")
        val node2Id = d2.string("nodeId")
        val name1 = d1.string("nodeName")
        val name2 = d2.string("nodeName")
        val projectId = d1.string("projectId")

        assertTrue(runBlocking { app.container.resetForTests(ChannelNodeClient.create(), FakeUiKimiGateway()) })
        val viewModel = launch()
        val firstPair = runBlocking { app.container.pair(d1.string("qrPayload")) }
        assertTrue("first fixture pairing failed: ${firstPair.exceptionOrNull()}", firstPair.isSuccess)
        CollabTestSupport.waitFor("first fixture paired") {
            val state = viewModel.uiState.value
            state.pairedNodes.map { it.nodeId } == listOf(node1Id)
        }
        CollabTestSupport.waitFor("first fixture synced via LAN", timeoutMs = 30_000) {
            val state = viewModel.uiState.value
            state.nodeInfoByNode[node1Id] != null &&
                state.syncStatusByNode[node1Id]?.connected == true &&
                state.nodeRoutes[node1Id]?.isLan == true &&
                state.projects.any { it.nodeId == node1Id && it.id == projectId } &&
                state.agents.count { it.nodeId == node1Id } >= 6
        }
        val secondPair = runBlocking { app.container.pair(d2.string("qrPayload")) }
        assertTrue("second fixture pairing failed: ${secondPair.exceptionOrNull()}", secondPair.isSuccess)
        CollabTestSupport.waitFor("second fixture paired and synced via LAN", timeoutMs = 30_000) {
            val state = viewModel.uiState.value
            state.pairedNodes.map { it.nodeId }.toSet() == setOf(node1Id, node2Id) &&
                state.nodeInfoByNode[node2Id] != null &&
                state.syncStatusByNode[node2Id]?.connected == true &&
                state.nodeRoutes[node1Id]?.isLan == true &&
                state.nodeRoutes[node2Id]?.isLan == true &&
                state.projects.any { it.nodeId == node2Id && it.id == projectId } &&
                state.agents.count { it.nodeId == node2Id } >= 6
        }
        val state = viewModel.uiState.value
        assertEquals(
            setOf("small", "omp-small", "good", "omp-good", "slow", "omp-slow"),
            state.agents.filter { it.nodeId == node2Id }.map { it.id }.toSet(),
        )

        // Capabilities: two-node list with status/path/last-synced/actions.
        runOnMain { viewModel.navigate(AppRoute.Node) }
        waitForTag("node_row_$node1Id")
        waitForTag("node_row_$node2Id")
        composeRule.waitUntil(10_000) {
            composeRule.onAllNodesWithText("Path: LAN").fetchSemanticsNodes().size == 2
        }
        composeRule.onNodeWithText(name1).assertIsDisplayed()
        composeRule.onNodeWithText(name2).assertIsDisplayed()
        composeRule.onNodeWithTag("node_name_$node1Id").assertIsDisplayed()
        composeRule.onNodeWithTag("node_sync_state_$node1Id").assertIsDisplayed()
        composeRule.onNodeWithTag("node_path_$node1Id").assertIsDisplayed()
        composeRule.onNodeWithTag("node_endpoints_$node1Id").assertIsDisplayed()
        composeRule.onNodeWithTag("node_last_synced_$node1Id").assertIsDisplayed()
        composeRule.onNodeWithTag("node_rescan_$node1Id").assertIsDisplayed()
        composeRule.onNodeWithTag("node_unpair_$node1Id").assertIsDisplayed()
        composeRule.onNodeWithText("Add Agent Node").assertIsDisplayed()
        val root = composeRule.onNodeWithTag("settings_node_screen").fetchSemanticsNode().boundsInRoot
        val row1 = composeRule.onNodeWithTag("node_row_$node1Id").fetchSemanticsNode().boundsInRoot
        val row2 = composeRule.onNodeWithTag("node_row_$node2Id").fetchSemanticsNode().boundsInRoot
        assertTrue("node rows must not overlap", row1.bottom <= row2.top)
        assertTrue("node rows must stay within screen", row1.left >= root.left && row2.right <= root.right + 1f)
        assertTrue("node rows must be visible", row1.top >= root.top && row2.bottom <= root.bottom + 1f)
        assertTrue(
            "node list rows should share consistent height: $row1 vs $row2",
            abs(row1.height - row2.height) <= 2f,
        )
        listOf("node_name", "node_short_id", "node_sync_state", "node_path", "node_endpoints", "node_last_synced").forEach { prefix ->
            val bounds = composeRule.onNodeWithTag("${prefix}_$node1Id").fetchSemanticsNode().boundsInRoot
            assertBoundsInside("$prefix within node row", bounds, row1)
        }
        val shotNodeList = capture("c2-node-list.png")
        record(
            "node-list",
            "row1=${row1.height} row2=${row2.height} screen=${root.width}x${root.height} file=${shotNodeList.absolutePath}",
        )

        // Group cards span both nodes with one node badge per executor on the level-1 list.
        runOnMain { viewModel.navigate(AppRoute.ChildAgents) }
        waitForTag("settings_child_agents_screen")
        listOf("builtin", "omp").forEach { executor ->
            waitForTag("child_agent_group_$executor")
            listOf(node1Id, node2Id).forEach { nodeId ->
                waitForTag("child_agent_group_node_${executor}_$nodeId")
            }
        }
        composeRule.onAllNodesWithText(name1).assertCountEquals(2)
        composeRule.onAllNodesWithText(name2).assertCountEquals(2)
        val groupBuiltin = composeRule.onNodeWithTag("child_agent_group_builtin").fetchSemanticsNode().boundsInRoot
        val groupOmp = composeRule.onNodeWithTag("child_agent_group_omp").fetchSemanticsNode().boundsInRoot
        assertEquals("group cards share width", groupBuiltin.width, groupOmp.width, 1f)
        assertTrue("group cards are ordered builtin -> omp", groupBuiltin.bottom <= groupOmp.top + 1f)
        capture("c2-child-agents.png")
        record(
            "child-agents-multinode",
            "builtin=${groupBuiltin.width}x${groupBuiltin.height} omp=${groupOmp.width}x${groupOmp.height}",
        )
        composeRule.onNodeWithTag("child_agent_group_node_builtin_$node2Id").performClick()
        waitForTag("settings_child_agent_group_screen")
        listOf("small", "good", "slow").forEach { tier ->
            waitForTag("child_agent_group_tier_$tier")
        }
        val tierSmall = composeRule.onNodeWithTag("child_agent_group_tier_small").fetchSemanticsNode().boundsInRoot
        val tierGood = composeRule.onNodeWithTag("child_agent_group_tier_good").fetchSemanticsNode().boundsInRoot
        val tierSlow = composeRule.onNodeWithTag("child_agent_group_tier_slow").fetchSemanticsNode().boundsInRoot
        assertEquals("tier cards share width", tierSmall.width, tierGood.width, 1f)
        assertEquals("group tier cards share width", tierGood.width, tierSlow.width, 1f)
        assertTrue("group tier cards are ordered small -> good -> slow", tierSmall.bottom <= tierGood.top + 1f && tierGood.bottom <= tierSlow.top + 1f)
        capture("c2-child-agent-group.png")
        record(
            "child-agent-group-multinode",
            "small=${tierSmall.width}x${tierSmall.height} good=${tierGood.width}x${tierGood.height} slow=${tierSlow.width}x${tierSlow.height}",
        )
        composeRule.onNodeWithTag("child_agent_group_tier_good").performClick()
        waitForTag("settings_child_agent_detail_screen")
        waitForTag("child_agent_detail_summary")
        waitForTag("child_agent_detail_node_badge")
        assertEquals(AppRoute.ChildAgentDetail("good", node2Id), viewModel.uiState.value.route)
        capture("c2-child-agent-detail.png")
        runOnMain { viewModel.back() }
        waitForTag("settings_child_agent_group_screen")
        runOnMain { viewModel.back() }
        waitForTag("settings_child_agents_screen")

        // Director task tool sees two matching nodes and shows NodePickerDialog.
        val stores = app.container.stores!!
        val args = org.json.JSONObject()
            .put("projectId", projectId)
            .put("tier", "small")
            .put("brief", "C2 multi-node picker task")
            .toString()
        val toolJob = scope.async {
            stores.tools.execute(
                ModelToolCall(id = "c2-picker", name = "task", arguments = args),
                "assistant:c2:0",
            )
        }
        CollabTestSupport.waitFor("node picker pending") {
            viewModel.uiState.value.pendingNodeSelection != null
        }
        waitForTag("node_picker_dialog")
        composeRule.onNodeWithText("Choose a node").assertIsDisplayed()
        waitForTag("node_picker_row_$node1Id")
        waitForTag("node_picker_row_$node2Id")
        val dialogRoot = composeRule.onNodeWithTag("node_picker_dialog").fetchSemanticsNode().boundsInRoot
        val pick1 = composeRule.onNodeWithTag("node_picker_row_$node1Id").fetchSemanticsNode().boundsInRoot
        val pick2 = composeRule.onNodeWithTag("node_picker_row_$node2Id").fetchSemanticsNode().boundsInRoot
        assertTrue("picker rows must not overlap", pick1.bottom <= pick2.top)
        assertBoundsInside("picker node 1 within dialog", pick1, dialogRoot)
        assertBoundsInside("picker node 2 within dialog", pick2, dialogRoot)
        assertTrue("picker rows should share consistent height", abs(pick1.height - pick2.height) <= 2f)
        val shotPicker = capture("c2-node-picker.png")
        record("node-picker", "row1=${pick1.height} row2=${pick2.height} dialog=${dialogRoot.width}x${dialogRoot.height} file=${shotPicker.absolutePath}")
        composeRule.onNodeWithTag("node_picker_row_$node2Id").performClick()
        CollabTestSupport.waitFor("node picker closed") { viewModel.uiState.value.pendingNodeSelection == null }
        val rawResult = runBlocking { withTimeout(30_000) { toolJob.await() } }
        val workerObj = NodeJson.parseToJsonElement(rawResult).jsonObject
        assertTrue(
            "task tool failed: $rawResult",
            workerObj["id"] != null && workerObj["status"] != null,
        )
        val workerId = workerObj["id"]!!.jsonPrimitive.content
        CollabTestSupport.waitFor("worker recorded on chosen node", timeoutMs = 20_000) {
            val current = viewModel.uiState.value
            current.workers.any { it.id == workerId } && current.workerNodeIds[workerId] == node2Id
        }

        // Tasks list carries the owning-node badge.
        runOnMain { viewModel.navigate(AppRoute.Tasks) }
        waitForTag("tasks_screen")
        waitForTag("worker_card_$workerId")
        waitForTag("worker_card_node_$workerId", unmerged = true)
        composeRule.onNodeWithText(name2).assertIsDisplayed()
        val workerCard = composeRule.onNodeWithTag("worker_card_$workerId").fetchSemanticsNode().boundsInRoot
        val badge = composeRule.onNodeWithTag("worker_card_node_$workerId", useUnmergedTree = true)
            .fetchSemanticsNode().boundsInRoot
        assertBoundsInside("task node badge inside worker card", badge, workerCard)
        capture("c2-tasks-node-badge.png")

        // Worker detail resolves by nodeId and shows the node badge.
        composeRule.onNodeWithTag("worker_card_open_$workerId").performClick()
        waitForTag("worker_detail_screen")
        waitForTag("worker_detail_node_badge")
        assertEquals(AppRoute.WorkerDetail(workerId, node2Id), viewModel.uiState.value.route)
        composeRule.onNodeWithText(name2).assertIsDisplayed()
        capture("c2-worker-detail.png")
        runOnMain { viewModel.back() }
        waitForTag("tasks_screen")

        // Chat worker card carries the same node badge.
        runOnMain { viewModel.navigate(AppRoute.Chat) }
        waitForTag("chat_screen")
        waitForTag("timeline_task")
        waitForTag("timeline_task_node_$workerId", unmerged = true)
        composeRule.onNodeWithText(name2).assertIsDisplayed()
        capture("c2-chat-worker-card.png")
        record("screenshots-dir", screenshotDir().absolutePath)
    }

    @Test
    fun relayFixtureShowsRelayPathLabelInNodeList() {
        val relay = descriptor("relayFixtureBase64")
        assumeTrue("relayFixtureBase64 is required", relay != null)
        val d = requireNotNull(relay)
        val nodeId = d.string("nodeId")
        val name = d.string("nodeName")
        val projectId = d.string("projectId")

        assertTrue(runBlocking { app.container.resetForTests(ChannelNodeClient.create(), FakeUiKimiGateway()) })
        val viewModel = launch()
        val paired = runBlocking { app.container.pair(d.string("qrPayload")) }
        assertTrue("relay fixture pairing failed: ${paired.exceptionOrNull()}", paired.isSuccess)
        CollabTestSupport.waitFor("relay fixture paired via fallback", timeoutMs = 40_000) {
            viewModel.uiState.value.pairedNodes.any { it.nodeId == nodeId }
        }
        CollabTestSupport.waitFor("relay fixture synced and router last-good is relay", timeoutMs = 40_000) {
            val state = viewModel.uiState.value
            state.nodeInfoByNode[nodeId] != null &&
                state.syncStatusByNode[nodeId]?.connected == true &&
                state.nodeRoutes[nodeId]?.isRelay == true &&
                state.projects.any { it.nodeId == nodeId && it.id == projectId }
        }
        runOnMain { viewModel.navigate(AppRoute.Node) }
        waitForTag("node_row_$nodeId")
        composeRule.waitUntil(20_000) {
            composeRule.onAllNodesWithText("Path: Relay").fetchSemanticsNodes().isNotEmpty()
        }
        composeRule.onNodeWithTag("node_path_$nodeId").assertIsDisplayed()
        composeRule.onNodeWithText("Relay", substring = true).assertIsDisplayed()
        composeRule.onNodeWithText(name).assertIsDisplayed()
        val shot = capture("c2-node-relay-path.png")
        record("node-relay", "endpoints=${stateEndpoints(viewModel, nodeId)} path=Relay file=${shot.absolutePath}")
    }

    private fun stateEndpoints(viewModel: CollabViewModel, nodeId: String): String =
        viewModel.uiState.value.pairedNodes.firstOrNull { it.nodeId == nodeId }
            ?.endpoints?.joinToString("|") { "${it.type}:${it.url}" }.orEmpty()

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

    private fun descriptor(arg: String): JsonObject? {
        val encoded = InstrumentationRegistry.getArguments().getString(arg)
        if (encoded.isNullOrBlank()) return null
        return NodeJson.parseToJsonElement(
            String(Base64.decode(encoded, Base64.DEFAULT), Charsets.UTF_8),
        ).jsonObject
    }

    private fun JsonObject.string(key: String): String = this[key]!!.jsonPrimitive.content

    private fun waitForTag(tag: String, unmerged: Boolean = false) {
        composeRule.waitUntil(20_000) {
            composeRule.onAllNodesWithTag(tag, useUnmergedTree = unmerged)
                .fetchSemanticsNodes().isNotEmpty()
        }
        composeRule.waitForIdle()
    }

    private fun assertBoundsInside(label: String, inner: Rect, outer: Rect) {
        assertTrue(
            "$label: inner=$inner outer=$outer",
            inner.left >= outer.left - 1f && inner.right <= outer.right + 1f &&
                inner.top >= outer.top - 1f && inner.bottom <= outer.bottom + 1f,
        )
    }

    private fun screenshotDir(): File {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        return File(context.getExternalFilesDir(null), "screenshots").apply { mkdirs() }
    }

    private fun capture(name: String): File {
        composeRule.waitForIdle()
        SystemClock.sleep(350)
        InstrumentationRegistry.getInstrumentation().waitForIdleSync()
        val bitmap = InstrumentationRegistry.getInstrumentation().uiAutomation.takeScreenshot()
        assertNotNull("screenshot $name failed", bitmap)
        val file = File(screenshotDir(), name)
        FileOutputStream(file).use { out ->
            requireNotNull(bitmap).compress(Bitmap.CompressFormat.PNG, 100, out)
        }
        return file
    }

    private fun record(event: String, details: String) {
        File(screenshotDir(), "layout-metrics.txt").appendText("$event: $details\n")
    }
}
