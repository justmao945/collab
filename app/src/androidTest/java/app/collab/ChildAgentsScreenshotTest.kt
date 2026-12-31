package app.collab

import android.graphics.Bitmap
import android.os.SystemClock
import android.view.WindowManager
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertTextEquals
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createEmptyComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.lifecycle.ViewModelProvider
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import app.collab.model.ChildAgentExecutorIds
import app.collab.model.ChildAgentTier
import app.collab.model.NodeInfo
import app.collab.model.ProjectInfo
import java.io.File
import java.io.FileOutputStream
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/**
 * Deterministic visual capture of the child-agent hierarchy: equal-height hub cards, equal-height
 * level-1 executor cards with in-use/status pills (builtin and omp active), equal-height level-2
 * tier cards with single-line config chips, multi-node badges, a third catalog executor (`claude`)
 * and the unconfigured state.
 */
@RunWith(AndroidJUnit4::class)
class ChildAgentsScreenshotTest : ChildAgentScreenshotTestBase() {
    @Test
    fun captureChildAgentHierarchyScreens() {
        assumeTrue(
            "Per-app locale switching requires Android 13+",
            android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.TIRAMISU,
        )
        setLocale("en-US")
        CollabTestSupport.setNightMode("no")
        shell("wm size reset")

        // A: Single node — level 1 builtin selected, level 2 builtin, omp selected, level 2 omp roles.
        val single = FakeUiNodeGateway().apply {
            projects = listOf(ProjectInfo("p1", "App", "/work/p1", 0))
            agents = fakeNodeAgents(ompConfigured = true)
            agentDetails = fakeAgentDetails(ompConfigured = true)
        }
        assertTrue(runBlocking { app.container.resetForTests(single, FakeUiKimiGateway()) })
        runBlocking { app.container.stores!!.cache.savePaired(CollabTestSupport.pairedNode()) }
        launchAndWait(expectAgents = 6)
        runOnMain { viewModel.navigate(AppRoute.Agents) }
        waitForTag("settings_agents_screen")
        val hubDirector = bounds("agent_row_director")
        val hubChildren = bounds("agent_row_children")
        assertEquals("hub cards share height", hubDirector.height, hubChildren.height, 1f)
        assertEquals("hub cards share width", hubDirector.width, hubChildren.width, 1f)
        recordBanner("agents-hub director=$hubDirector children=$hubChildren")
        capture("00-agents-hub.png")
        composeRule.onNodeWithTag("agent_row_children").performClick()
        waitForTag("settings_child_agents_screen")
        waitForTag("child_agent_group_builtin")
        waitForTag("child_agent_group_omp")
        val screen = bounds("settings_child_agents_screen")
        val builtinGroup = bounds("child_agent_group_builtin")
        val ompGroup = bounds("child_agent_group_omp")
        val inUsePill = bounds("child_agent_group_in_use_list")
        assertEquals("level-1 group cards share width", builtinGroup.width, ompGroup.width, 1f)
        assertEquals("level-1 group cards share height", builtinGroup.height, ompGroup.height, 1f)
        assertTrue("builtin group sits above omp group", builtinGroup.bottom <= ompGroup.top + 1f)
        assertTrue(
            "level-1 group cards stay inside the screen",
            listOf(builtinGroup, ompGroup).all { card ->
                card.left >= screen.left - 1f && card.right <= screen.right + 1f
            },
        )
        assertInside("child_agent_group_in_use_list", "child_agent_group_builtin")
        assertInside("child_agent_group_status_omp", "child_agent_group_omp")
        composeRule.onNodeWithTag("child_agent_group_info_builtin", useUnmergedTree = true)
            .assertTextEquals("3 tiers · DeepSeek V4.1 Flash / Kimi K3.1 Pro")
        composeRule.onNodeWithTag("child_agent_group_info_omp", useUnmergedTree = true)
            .assertTextEquals("3 tiers · Kimi K3.2 Flash")
        assertNoTag("child_agent_group_radio_builtin")
        assertNoTag("child_agent_group_radio_omp")
        assertNoTag("child_agent_group_status_builtin")
        recordBanner(
            "level1-builtin-selected screen=$screen builtin=$builtinGroup omp=$ompGroup " +
                "in-use=$inUsePill omp-status=${bounds("child_agent_group_status_omp")} " +
                "builtin-info=${bounds("child_agent_group_info_builtin")} " +
                "omp-info=${bounds("child_agent_group_info_omp")}",
        )
        capture("01-child-agents-builtin-selected.png")

        composeRule.onNodeWithTag("child_agent_group_builtin").performClick()
        waitForTag("settings_child_agent_group_screen")
        waitForTag("child_agent_group_in_use")
        waitForTag("child_agent_group_tier_small")
        waitForTag("child_agent_group_tier_good")
        waitForTag("child_agent_group_tier_slow")
        assertEquals(
            "no per-tier switches remain",
            0,
            composeRule.onAllNodesWithTag("child_agent_group_switch_small", useUnmergedTree = true)
                .fetchSemanticsNodes().size,
        )
        val tierSmall = bounds("child_agent_group_tier_small")
        val tierGood = bounds("child_agent_group_tier_good")
        val tierSlow = bounds("child_agent_group_tier_slow")
        assertEquals("level-2 tier cards share width", tierSmall.width, tierGood.width, 1f)
        assertEquals("level-2 tier cards share width", tierGood.width, tierSlow.width, 1f)
        assertEquals("level-2 tier cards share height", tierSmall.height, tierGood.height, 1f)
        assertEquals("level-2 tier cards share height", tierGood.height, tierSlow.height, 1f)
        assertTrue(
            "level-2 tier cards are ordered small -> good -> slow",
            tierSmall.bottom <= tierGood.top + 1f && tierGood.bottom <= tierSlow.top + 1f,
        )
        assertChips("small", listOf("DeepSeek V4.1 Flash", "Thinking low", "1M context"), "child_agent_group_tier_small")
        assertChips("good", listOf("DeepSeek V4.1 Flash", "Thinking high", "1M context"), "child_agent_group_tier_good")
        assertChips("slow", listOf("Kimi K3.1 Pro", "Thinking max", "1M context"), "child_agent_group_tier_slow")
        recordBanner(
            "level2-builtin in-use=${bounds("child_agent_group_in_use")} " +
                "small=$tierSmall good=$tierGood slow=$tierSlow " +
                "chips-small=${bounds("child_agent_group_tier_summary_small")} " +
                "chips-good=${bounds("child_agent_group_tier_summary_good")} " +
                "chips-slow=${bounds("child_agent_group_tier_summary_slow")}",
        )
        capture("02-child-agent-builtin.png")
        composeRule.onNodeWithTag("top_bar_back").performClick()
        waitForTag("settings_child_agents_screen")
        composeRule.onNodeWithTag("child_agent_group_omp").performClick()
        waitForTag("settings_child_agent_group_screen")
        waitForTag("child_agent_group_use")
        composeRule.onNodeWithTag("child_agent_group_use").performClick()
        CollabTestSupport.waitFor("omp selected") {
            viewModel.uiState.value.childAgentExecutor == ChildAgentExecutorIds.OMP
        }
        composeRule.waitForIdle()
        waitForTag("child_agent_group_in_use")
        composeRule.onNodeWithTag("top_bar_back").performClick()
        waitForTag("settings_child_agents_screen")
        assertInside("child_agent_group_in_use_list", "child_agent_group_omp")
        assertEquals(
            "level-1 group cards share height",
            bounds("child_agent_group_builtin").height,
            bounds("child_agent_group_omp").height,
            1f,
        )
        recordBanner(
            "level1-omp-selected builtin=${bounds("child_agent_group_builtin")} " +
                "omp=${bounds("child_agent_group_omp")} in-use=${bounds("child_agent_group_in_use_list")} " +
                "builtin-status=${bounds("child_agent_group_status_builtin")}",
        )
        capture("03-child-agents-omp-selected.png")
        composeRule.onNodeWithTag("child_agent_group_omp").performClick()
        waitForTag("settings_child_agent_group_screen")
        waitForTag("child_agent_group_in_use")
        waitForTag("child_agent_group_tier_small")
        waitForTag("child_agent_group_tier_good")
        waitForTag("child_agent_group_tier_slow")
        assertTrue(
            "resolved omp level 2 hides the fallback name",
            composeRule.onAllNodesWithText("omp default", substring = true, useUnmergedTree = true)
                .fetchSemanticsNodes().isEmpty(),
        )
        assertChips("small", listOf("Role smol", "Kimi K3.2 Flash", "Thinking high"), "child_agent_group_tier_small")
        assertChips("good", listOf("Role task", "Kimi K3.2 Flash", "Thinking high"), "child_agent_group_tier_good")
        assertChips("slow", listOf("Role slow", "Kimi K3.2 Flash", "Thinking high"), "child_agent_group_tier_slow")
        val ompSmall = bounds("child_agent_group_tier_small")
        val ompGood = bounds("child_agent_group_tier_good")
        val ompSlow = bounds("child_agent_group_tier_slow")
        assertEquals("omp tier cards share width", ompSmall.width, ompGood.width, 1f)
        assertEquals("omp tier cards share width", ompGood.width, ompSlow.width, 1f)
        assertEquals("omp tier cards share height", ompSmall.height, ompGood.height, 1f)
        assertEquals("omp tier cards share height", ompGood.height, ompSlow.height, 1f)
        recordBanner(
            "level2-omp in-use=${bounds("child_agent_group_in_use")} " +
                "small=$ompSmall good=$ompGood slow=$ompSlow " +
                "chips-small=${bounds("child_agent_group_tier_summary_small")} " +
                "chips-good=${bounds("child_agent_group_tier_summary_good")} " +
                "chips-slow=${bounds("child_agent_group_tier_summary_slow")}",
        )
        capture("04-child-agent-omp.png")
        composeRule.onNodeWithTag("child_agent_group_tier_good").performClick()
        waitForTag("settings_child_agent_detail_screen")
        waitForTag("child_agent_role_value")
        composeRule.onNodeWithTag("child_agent_role_value", useUnmergedTree = true)
            .assertTextEquals("task")
        composeRule.onNodeWithTag("child_agent_model_value", useUnmergedTree = true)
            .assertTextEquals("Kimi Code · Kimi K3.2 Flash")
        composeRule.onNodeWithTag("child_agent_thinking_value", useUnmergedTree = true)
            .assertTextEquals("high")
        composeRule.onNodeWithTag("child_agent_context_window_value", useUnmergedTree = true)
            .assertTextEquals("1M")
        listOf(
            "child_agent_detail_summary", "child_agent_prompt_toggle",
            "child_agent_tools_toggle", "child_agent_threshold_value",
        ).forEach(::assertNoTag)
        recordBanner(
            "omp-detail role=${bounds("child_agent_role_value")} " +
                "model=${bounds("child_agent_model_value")} " +
                "thinking=${bounds("child_agent_thinking_value")} " +
                "context=${bounds("child_agent_context_window_value")}",
        )
        capture("04b-child-agent-omp-detail.png")
        closeScenario()
        // B: Multi-node level 1 (node badges) and level 2 for one node.
        val node1 = CollabTestSupport.pairedNode(
            nodeId = "node-1",
            nodeName = "Studio",
            deviceId = "device-1",
            token = "token-1",
        )
        val node2 = CollabTestSupport.pairedNode(
            nodeId = "node-2",
            nodeName = "Laptop",
            deviceId = "device-2",
            token = "token-2",
        )
        val multiProjects = listOf(ProjectInfo("p1", "App", "/work/p1", 0))
        val multiAgents = fakeNodeAgents()
        val multiDetails = fakeAgentDetails()
        val multi = FakeUiNodeGateway().apply {
            nodeInfosByNode = mapOf(
                "node-1" to NodeInfo("node-1", "Studio", "0.2.0", "2026-01-01T00:00:00Z"),
                "node-2" to NodeInfo("node-2", "Laptop", "0.2.0", "2026-01-01T00:00:00Z"),
            )
            projectsByNode = mapOf("node-1" to multiProjects, "node-2" to multiProjects)
            agentsByNode = mapOf("node-1" to multiAgents, "node-2" to multiAgents)
            agentDetailsByNode = mapOf("node-1" to multiDetails, "node-2" to multiDetails)
        }
        assertTrue(runBlocking { app.container.resetForTests(multi, FakeUiKimiGateway()) })
        runBlocking {
            app.container.stores!!.cache.savePaired(node1)
            app.container.stores!!.cache.savePaired(node2)
        }
        launchAndWait(expectAgents = 12)
        CollabTestSupport.waitFor("both nodes synced") {
            val state = viewModel.uiState.value
            state.syncStatusByNode.keys.containsAll(listOf("node-1", "node-2")) &&
                listOf("node-1", "node-2").all { nodeId ->
                    val sync = state.syncStatusByNode[nodeId]
                    sync?.connected == true && sync.lastError == null && sync.lastSyncedAt > 0L
                }
        }
        runOnMain { viewModel.navigate(AppRoute.ChildAgents) }
        waitForTag("settings_child_agents_screen")
        waitForTag("child_agent_group_builtin")
        waitForTag("child_agent_group_omp")
        waitForTag("child_agent_group_node_builtin_node-2")
        val multiBuiltin = bounds("child_agent_group_builtin")
        val multiOmp = bounds("child_agent_group_omp")
        assertEquals("multinode group cards share width", multiBuiltin.width, multiOmp.width, 1f)
        assertEquals("multinode group cards share height", multiBuiltin.height, multiOmp.height, 1f)
        assertTrue("multinode group cards ordered", multiBuiltin.bottom <= multiOmp.top + 1f)
        recordBanner(
            "level1-multinode builtin=$multiBuiltin omp=$multiOmp " +
                "badge-studio=${bounds("child_agent_group_node_builtin_node-1")} " +
                "badge-laptop=${bounds("child_agent_group_node_builtin_node-2")}",
        )
        capture("05-child-agents-multinode.png")
        composeRule.onNodeWithTag("child_agent_group_node_builtin_node-2").performClick()
        waitForTag("settings_child_agent_group_screen")
        waitForTag("child_agent_group_in_use")
        waitForTag("child_agent_group_tier_small")
        waitForTag("child_agent_group_tier_slow")
        unmerged("child_agent_group_node_badge").assertIsDisplayed()
        val multiTierSmall = bounds("child_agent_group_tier_small")
        val multiTierGood = bounds("child_agent_group_tier_good")
        val multiTierSlow = bounds("child_agent_group_tier_slow")
        assertEquals("multinode tier cards share width", multiTierSmall.width, multiTierGood.width, 1f)
        assertEquals("multinode tier cards share width", multiTierGood.width, multiTierSlow.width, 1f)
        assertEquals("multinode tier cards share height", multiTierSmall.height, multiTierGood.height, 1f)
        assertEquals("multinode tier cards share height", multiTierGood.height, multiTierSlow.height, 1f)
        recordBanner(
            "level2-multinode badge=${bounds("child_agent_group_node_badge")} " +
                "small=$multiTierSmall good=$multiTierGood slow=$multiTierSlow",
        )
        capture("06-child-agent-multinode.png")
        closeScenario()

        // C: Fake catalog with a third executor (`claude`): three group cards, raw-id label.
        val claudeAgents = fakeNodeAgents() + fakeClaudeAgent(ChildAgentTier.SMALL)
        val claude = FakeUiNodeGateway().apply {
            projects = listOf(ProjectInfo("p1", "App", "/work/p1", 0))
            agents = claudeAgents
            agentDetails = claudeAgents.associate { it.id to fakeAgentDetail(it) }
        }
        assertTrue(runBlocking { app.container.resetForTests(claude, FakeUiKimiGateway()) })
        runBlocking { app.container.stores!!.cache.savePaired(CollabTestSupport.pairedNode()) }
        launchAndWait(expectAgents = 7)
        runOnMain { viewModel.navigate(AppRoute.ChildAgents) }
        waitForTag("settings_child_agents_screen")
        waitForTag("child_agent_group_builtin")
        waitForTag("child_agent_group_omp")
        waitForTag("child_agent_group_claude")
        val claudeBuiltin = bounds("child_agent_group_builtin")
        val claudeOmp = bounds("child_agent_group_omp")
        val claudeCard = bounds("child_agent_group_claude")
        assertEquals("claude group card shares width", claudeBuiltin.width, claudeCard.width, 1f)
        assertEquals("claude group card shares width", claudeOmp.width, claudeCard.width, 1f)
        assertEquals("claude group card shares height", claudeBuiltin.height, claudeCard.height, 1f)
        assertEquals("claude group card shares height", claudeOmp.height, claudeCard.height, 1f)
        assertTrue(
            "third executor is ordered after builtin and omp",
            claudeOmp.bottom <= claudeCard.top + 1f,
        )
        assertNoTag("child_agent_group_radio_claude")
        assertInside("child_agent_group_status_claude", "child_agent_group_claude")
        recordBanner(
            "level1-claude builtin=$claudeBuiltin omp=$claudeOmp claude=$claudeCard " +
                "claude-info=${bounds("child_agent_group_info_claude")} " +
                "claude-status=${bounds("child_agent_group_status_claude")}",
        )
        capture("07-child-agents-claude.png")
        composeRule.onNodeWithTag("child_agent_group_claude").performClick()
        waitForTag("settings_child_agent_group_screen")
        waitForTag("child_agent_group_tier_slow")
        waitForTag("child_agent_group_use")
        assertChips("small", listOf("Claude Sonnet", "Thinking medium"), "child_agent_group_tier_small")
        assertChips("good", listOf("This node does not provide this tier"), "child_agent_group_tier_good")
        assertChips("slow", listOf("This node does not provide this tier"), "child_agent_group_tier_slow")
        assertEquals(
            "claude tier cards share height",
            bounds("child_agent_group_tier_small").height,
            bounds("child_agent_group_tier_good").height,
            1f,
        )
        assertEquals(
            "claude tier cards share height",
            bounds("child_agent_group_tier_good").height,
            bounds("child_agent_group_tier_slow").height,
            1f,
        )
        recordBanner(
            "level2-claude use=${bounds("child_agent_group_use")} " +
                "small=${bounds("child_agent_group_tier_small")} " +
                "good=${bounds("child_agent_group_tier_good")} " +
                "slow=${bounds("child_agent_group_tier_slow")} " +
                "chips-small=${bounds("child_agent_group_tier_summary_small")}",
        )
        capture("08-child-agent-claude.png")
        closeScenario()
        // D: Unconfigured omp — neutral status pill and disabled use button.
        val unconfigured = FakeUiNodeGateway().apply {
            projects = listOf(ProjectInfo("p1", "App", "/work/p1", 0))
            agents = fakeNodeAgents(ompConfigured = false)
            agentDetails = fakeAgentDetails(ompConfigured = false)
        }
        assertTrue(runBlocking { app.container.resetForTests(unconfigured, FakeUiKimiGateway()) })
        runBlocking { app.container.stores!!.cache.savePaired(CollabTestSupport.pairedNode()) }
        launchAndWait(expectAgents = 6)
        runOnMain { viewModel.navigate(AppRoute.ChildAgents) }
        waitForTag("settings_child_agents_screen")
        waitForTag("child_agent_group_omp")
        assertNoTag("child_agent_group_radio_omp")
        assertInside("child_agent_group_in_use_list", "child_agent_group_builtin")
        assertInside("child_agent_group_status_omp", "child_agent_group_omp")
        assertEquals(
            "unconfigured group card shares height",
            bounds("child_agent_group_builtin").height,
            bounds("child_agent_group_omp").height,
            1f,
        )
        recordBanner(
            "level1-omp-unconfigured builtin=${bounds("child_agent_group_builtin")} " +
                "omp=${bounds("child_agent_group_omp")} " +
                "in-use=${bounds("child_agent_group_in_use_list")} " +
                "omp-status=${bounds("child_agent_group_status_omp")}",
        )
        capture("09-child-agents-omp-unconfigured.png")
        composeRule.onNodeWithTag("child_agent_group_omp").performClick()
        waitForTag("settings_child_agent_group_screen")
        waitForTag("child_agent_group_use")
        composeRule.onNodeWithTag("child_agent_group_use").assertIsNotEnabled()
        assertChips("small", listOf("Not configured"), "child_agent_group_tier_small")
        recordBanner(
            "level2-omp-unconfigured use=${bounds("child_agent_group_use")} " +
                "small=${bounds("child_agent_group_tier_small")} " +
                "chips-small=${bounds("child_agent_group_tier_summary_small")}",
        )
        capture("10-child-agent-omp-unconfigured.png")
        closeScenario()
        // E: Unresolved omp — placeholder model falls back to roles and omits optional detail rows.
        val unresolved = FakeUiNodeGateway().apply {
            projects = listOf(ProjectInfo("p1", "App", "/work/p1", 0))
            agents = fakeNodeAgents(ompConfigured = true, ompResolved = false)
            agentDetails = fakeAgentDetails(ompConfigured = true, ompResolved = false)
        }
        assertTrue(runBlocking { app.container.resetForTests(unresolved, FakeUiKimiGateway()) })
        runBlocking { app.container.stores!!.cache.savePaired(CollabTestSupport.pairedNode()) }
        launchAndWait(expectAgents = 6)
        runOnMain { viewModel.navigate(AppRoute.ChildAgents) }
        waitForTag("settings_child_agents_screen")
        waitForTag("child_agent_group_omp")
        composeRule.onNodeWithTag("child_agent_group_info_omp", useUnmergedTree = true)
            .assertTextEquals("3 tiers · roles smol / task / slow")
        assertEquals(
            "unresolved omp group card shares height",
            bounds("child_agent_group_builtin").height,
            bounds("child_agent_group_omp").height,
            1f,
        )
        recordBanner(
            "level1-omp-unresolved builtin=${bounds("child_agent_group_builtin")} " +
                "omp=${bounds("child_agent_group_omp")} " +
                "omp-info=${bounds("child_agent_group_info_omp")}",
        )
        capture("11-child-agents-omp-unresolved.png")
        composeRule.onNodeWithTag("child_agent_group_omp").performClick()
        waitForTag("settings_child_agent_group_screen")
        waitForTag("child_agent_group_tier_slow")
        waitForTag("child_agent_group_use")
        assertChips("small", listOf("Role smol"), "child_agent_group_tier_small")
        assertChips("good", listOf("Role task"), "child_agent_group_tier_good")
        assertChips("slow", listOf("Role slow"), "child_agent_group_tier_slow")
        assertEquals(
            "unresolved omp tier cards share height",
            bounds("child_agent_group_tier_small").height,
            bounds("child_agent_group_tier_good").height,
            1f,
        )
        recordBanner(
            "level2-omp-unresolved small=${bounds("child_agent_group_tier_small")} " +
                "good=${bounds("child_agent_group_tier_good")} " +
                "slow=${bounds("child_agent_group_tier_slow")} " +
                "chips-small=${bounds("child_agent_group_tier_summary_small")}",
        )
        capture("12-child-agent-omp-unresolved.png")
        composeRule.onNodeWithTag("child_agent_group_tier_good").performClick()
        waitForTag("settings_child_agent_detail_screen")
        waitForTag("child_agent_role_value")
        composeRule.onNodeWithTag("child_agent_role_value", useUnmergedTree = true)
            .assertTextEquals("task")
        composeRule.onNodeWithTag("child_agent_model_value", useUnmergedTree = true)
            .assertTextEquals("omp default")
        assertNoTag("child_agent_thinking_value")
        assertNoTag("child_agent_context_window_value")
        assertNoTag("child_agent_detail_summary")
        assertNoTag("child_agent_prompt_toggle")
        assertNoTag("child_agent_tools_toggle")
        assertNoTag("child_agent_threshold_value")
        recordBanner(
            "omp-detail-unresolved role=${bounds("child_agent_role_value")} " +
                "model=${bounds("child_agent_model_value")}",
        )
        capture("13-child-agent-omp-detail-unresolved.png")
        closeScenario()
        recordBanner("screenshots-dir=${screenshotDir().absolutePath}")
    }
}
