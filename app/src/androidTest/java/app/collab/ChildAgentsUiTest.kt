package app.collab

import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertTextEquals
import androidx.compose.ui.test.hasAnyDescendant
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.lifecycle.ViewModelProvider
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import app.collab.model.ChildAgentExecutorIds
import app.collab.model.ChildAgentTier
import app.collab.model.NodeInfo
import app.collab.model.ProjectInfo
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class ChildAgentsUiTest : ChildAgentComposeTestBase() {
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
    fun levelOneCardsShareHeightAndInUseFollowsSelectedExecutor() {
        val viewModel = prepare(
            FakeUiNodeGateway().apply {
                projects = listOf(ProjectInfo("p1", "App", "/work/p1", 0))
                agents = fakeNodeAgents(ompConfigured = true)
                agentDetails = fakeAgentDetails(ompConfigured = true)
            },
            expectAgents = 6,
            navigate = AppRoute.Agents,
        )
        waitForTag("settings_agents_screen")
        val directorCard = bounds("agent_row_director")
        val childrenCard = bounds("agent_row_children")
        val scheduledCard = bounds("agent_row_scheduled")
        assertEquals("hub cards share height", directorCard.height, childrenCard.height, 1f)
        assertEquals("hub cards share height", childrenCard.height, scheduledCard.height, 1f)
        assertEquals("hub cards share width", directorCard.width, childrenCard.width, 1f)
        assertEquals("hub cards share width", childrenCard.width, scheduledCard.width, 1f)
        composeRule.onNodeWithTag("agent_row_children").performClick()
        waitForTag("settings_child_agents_screen")
        waitForTag("child_agent_group_builtin")
        waitForTag("child_agent_group_omp")
        waitForText("Built-in agent")
        waitForText("omp agent")
        waitForText("3 tiers · DeepSeek V4.1 Flash / Kimi K3.1 Pro")
        waitForText("3 tiers · Kimi K3.2 Flash")
        assertTrue(
            "resolved omp card never shows the fallback text",
            composeRule.onAllNodesWithText("omp default", substring = true, useUnmergedTree = true)
                .fetchSemanticsNodes().isEmpty() &&
                composeRule.onAllNodesWithText("Used for", substring = true, useUnmergedTree = true)
                    .fetchSemanticsNodes().isEmpty(),
        )
        assertTrue(
            "level-1 cards have no radios",
            listOf("builtin", "omp").all { executor ->
                composeRule.onAllNodesWithTag("child_agent_group_radio_$executor", useUnmergedTree = true)
                    .fetchSemanticsNodes().isEmpty()
            },
        )
        assertEquals(
            1,
            composeRule.onAllNodesWithText("Configured", useUnmergedTree = true).fetchSemanticsNodes().size,
        )
        assertEquals(
            1,
            composeRule.onAllNodesWithText("In use", useUnmergedTree = true).fetchSemanticsNodes().size,
        )
        val screen = bounds("settings_child_agents_screen")
        val builtin = bounds("child_agent_group_builtin")
        val omp = bounds("child_agent_group_omp")
        assertEquals("group cards share height", builtin.height, omp.height, 1f)
        assertEquals("group cards share width", builtin.width, omp.width, 1f)
        assertTrue("builtin group sits above omp group", builtin.bottom <= omp.top + 1f)
        assertTrue(listOf(builtin, omp).all { it.left >= screen.left - 1f && it.right <= screen.right + 1f })
        assertInside("child_agent_group_in_use_list", "child_agent_group_builtin")
        assertInside("child_agent_group_status_omp", "child_agent_group_omp")
        assertNoTag("child_agent_group_status_builtin")
        // Tapping the omp card opens its page without switching the selection first.
        composeRule.onNodeWithTag("child_agent_group_omp").performClick()
        waitForTag("settings_child_agent_group_screen")
        listOf("small", "good", "slow").forEach { waitForTag("child_agent_group_tier_$it") }
        assertEquals(
            AppRoute.ChildAgentGroup("omp", CollabTestSupport.TEST_NODE_ID),
            viewModel.uiState.value.route,
        )
        composeRule.onNodeWithTag("top_bar_title").assertTextEquals("omp agent")
        assertEquals(ChildAgentExecutorIds.BUILTIN, viewModel.uiState.value.childAgentExecutor)
        assertSummaryChips("small", listOf("Role smol", "Kimi K3.2 Flash", "Thinking high"))
        assertSummaryChips("good", listOf("Role task", "Kimi K3.2 Flash", "Thinking high"))
        assertSummaryChips("slow", listOf("Role slow", "Kimi K3.2 Flash", "Thinking high"))
        // Using the omp page switches the executor, persists, and the list pill follows.
        waitForTag("child_agent_group_use")
        assertNoTag("child_agent_group_in_use")
        composeRule.onNodeWithTag("child_agent_group_use").performClick()
        CollabTestSupport.waitFor("omp selected") {
            viewModel.uiState.value.childAgentExecutor == ChildAgentExecutorIds.OMP
        }
        composeRule.waitForIdle()
        waitForTag("child_agent_group_in_use")
        assertNoTag("child_agent_group_use")
        assertEquals(
            ChildAgentExecutorIds.OMP,
            runBlocking { app.container.stores!!.settings.getChildAgentExecutor() },
        )
        runOnMain { viewModel.back() }
        waitForTag("settings_child_agents_screen")
        assertEquals(AppRoute.ChildAgents, viewModel.uiState.value.route)
        assertInside("child_agent_group_in_use_list", "child_agent_group_omp")
        assertInside("child_agent_group_status_builtin", "child_agent_group_builtin")
        assertNoTag("child_agent_group_status_omp")
        assertEquals(
            "level-1 cards still share height",
            bounds("child_agent_group_builtin").height,
            bounds("child_agent_group_omp").height,
            1f,
        )
        // Opening the builtin page shows the Use button; using it moves the pill back.
        composeRule.onNodeWithTag("child_agent_group_builtin").performClick()
        waitForTag("settings_child_agent_group_screen")
        listOf("small", "good", "slow").forEach { waitForTag("child_agent_group_tier_$it") }
        assertEquals(
            AppRoute.ChildAgentGroup("builtin", CollabTestSupport.TEST_NODE_ID),
            viewModel.uiState.value.route,
        )
        composeRule.onNodeWithTag("top_bar_title").assertTextEquals("Built-in agent")
        waitForTag("child_agent_group_node_badge")
        waitForTag("child_agent_group_use")
        composeRule.onNodeWithText("Use this agent").assertIsDisplayed()
        assertNoTag("child_agent_group_in_use")
        assertSummaryChips("small", listOf("DeepSeek V4.1 Flash", "Thinking low", "1M context"))
        assertSummaryChips("good", listOf("DeepSeek V4.1 Flash", "Thinking high", "1M context"))
        assertSummaryChips("slow", listOf("Kimi K3.1 Pro", "Thinking max", "1M context"))
        assertTrue(
            "level 2 has no per-tier switches",
            listOf("small", "good", "slow").all { tier ->
                composeRule.onAllNodesWithTag("child_agent_group_switch_$tier", useUnmergedTree = true)
                    .fetchSemanticsNodes().isEmpty()
            },
        )
        val small = bounds("child_agent_group_tier_small")
        val good = bounds("child_agent_group_tier_good")
        val slow = bounds("child_agent_group_tier_slow")
        assertEquals("tier cards share width", small.width, good.width, 1f)
        assertEquals("tier cards share width", good.width, slow.width, 1f)
        assertEquals("tier cards share height", small.height, good.height, 1f)
        assertEquals("tier cards share height", good.height, slow.height, 1f)
        assertTrue("tier cards ordered", small.bottom <= good.top + 1f && good.bottom <= slow.top + 1f)
        assertInside("child_agent_group_tier_summary_small", "child_agent_group_tier_small")
        assertInside("child_agent_group_tier_summary_good", "child_agent_group_tier_good")
        assertInside("child_agent_group_tier_summary_slow", "child_agent_group_tier_slow")
        composeRule.onNodeWithTag("child_agent_group_use").performClick()
        CollabTestSupport.waitFor("builtin selected") {
            viewModel.uiState.value.childAgentExecutor == ChildAgentExecutorIds.BUILTIN
        }
        composeRule.waitForIdle()
        waitForTag("child_agent_group_in_use")
        assertNoTag("child_agent_group_use")
        assertEquals(
            ChildAgentExecutorIds.BUILTIN,
            runBlocking { app.container.stores!!.settings.getChildAgentExecutor() },
        )
        composeRule.onNodeWithTag("child_agent_group_tier_small").performClick()
        waitForTag("settings_child_agent_detail_screen")
        waitForTag("child_agent_detail_summary")
        assertEquals(
            AppRoute.ChildAgentDetail("small", CollabTestSupport.TEST_NODE_ID),
            viewModel.uiState.value.route,
        )
        runOnMain { viewModel.back() }
        waitForTag("settings_child_agent_group_screen")
        runOnMain { viewModel.back() }
        waitForTag("settings_child_agents_screen")
        assertInside("child_agent_group_in_use_list", "child_agent_group_builtin")
        assertInside("child_agent_group_status_omp", "child_agent_group_omp")
    }
    @Test
    fun ompPageShowsResolvedChipsAndDetailShowsReportedRows() {
        val viewModel = prepare(singleNodeGateway(ompConfigured = true), expectAgents = 6)
        waitForTag("child_agent_group_omp")
        waitForText("3 tiers · Kimi K3.2 Flash")
        composeRule.onNodeWithTag("child_agent_group_omp").performClick()
        waitForTag("settings_child_agent_group_screen")
        waitForTag("child_agent_group_tier_small")
        composeRule.onNodeWithTag("top_bar_title").assertTextEquals("omp agent")
        waitForTag("child_agent_group_use")
        assertSummaryChips("small", listOf("Role smol", "Kimi K3.2 Flash", "Thinking high"))
        assertSummaryChips("good", listOf("Role task", "Kimi K3.2 Flash", "Thinking high"))
        assertSummaryChips("slow", listOf("Role slow", "Kimi K3.2 Flash", "Thinking high"))
        assertTrue(
            "omp tier cards stay read-only",
            listOf("small", "good", "slow").all { tier ->
                composeRule.onAllNodesWithTag("child_agent_group_switch_$tier")
                    .fetchSemanticsNodes().isEmpty()
            },
        )
        val small = bounds("child_agent_group_tier_small")
        val good = bounds("child_agent_group_tier_good")
        val slow = bounds("child_agent_group_tier_slow")
        assertEquals("omp tier cards share height", small.height, good.height, 1f)
        assertEquals("omp tier cards share height", good.height, slow.height, 1f)
        composeRule.onNodeWithTag("child_agent_group_use").performClick()
        CollabTestSupport.waitFor("omp selected") {
            viewModel.uiState.value.childAgentExecutor == ChildAgentExecutorIds.OMP
        }
        composeRule.waitForIdle()
        waitForTag("child_agent_group_in_use")
        composeRule.onNodeWithTag("child_agent_group_tier_good").performClick()
        waitForTag("settings_child_agent_detail_screen")
        waitForTag("child_agent_detail_node_badge")
        waitForTag("child_agent_role_value")
        composeRule.onNodeWithTag("child_agent_role_value").assertTextEquals("task")
        composeRule.onNodeWithTag("child_agent_model_value")
            .assertTextEquals("Kimi Code · Kimi K3.2 Flash")
        composeRule.onNodeWithTag("child_agent_thinking_value").assertTextEquals("high")
        composeRule.onNodeWithTag("child_agent_context_window_value").assertTextEquals("1M")
        composeRule.onNodeWithText("omp Good").assertIsDisplayed()
        val detailTags = listOf(
            "child_agent_detail_summary", "child_agent_prompt_toggle",
            "child_agent_tools_toggle", "child_agent_threshold_value", "child_agent_effort_value",
            "child_agent_threshold_label",
        )
        assertTrue(
            "omp detail never shows prompt, tools or threshold",
            detailTags.all {
                composeRule.onAllNodesWithTag(it, useUnmergedTree = true).fetchSemanticsNodes().isEmpty()
            } &&
                composeRule.onAllNodesWithText(
                    "Compacts older context",
                    substring = true,
                    useUnmergedTree = true,
                ).fetchSemanticsNodes().isEmpty(),
        )
        runOnMain { viewModel.back() }
        waitForTag("settings_child_agent_group_screen")
        runOnMain { viewModel.back() }
        waitForTag("settings_child_agents_screen")
        assertInside("child_agent_group_in_use_list", "child_agent_group_omp")
        assertInside("child_agent_group_status_builtin", "child_agent_group_builtin")
        assertNoTag("child_agent_group_status_omp")
    }
    @Test
    fun unresolvedOmpFallsBackToRolesAndOmitsDetailExtras() {
        val gateway = FakeUiNodeGateway().apply {
            projects = listOf(ProjectInfo("p1", "App", "/work/p1", 0))
            agents = fakeNodeAgents(ompConfigured = true, ompResolved = false)
            agentDetails = fakeAgentDetails(ompConfigured = true, ompResolved = false)
        }
        val viewModel = prepare(gateway, expectAgents = 6)
        waitForTag("child_agent_group_omp")
        waitForText("3 tiers · roles smol / task / slow")
        composeRule.onNodeWithTag("child_agent_group_omp").performClick()
        waitForTag("settings_child_agent_group_screen")
        waitForTag("child_agent_group_tier_small")
        assertSummaryChips("small", listOf("Role smol"))
        assertSummaryChips("good", listOf("Role task"))
        assertSummaryChips("slow", listOf("Role slow"))
        composeRule.onNodeWithTag("child_agent_group_tier_good").performClick()
        waitForTag("settings_child_agent_detail_screen")
        waitForTag("child_agent_role_value")
        composeRule.onNodeWithTag("child_agent_role_value").assertTextEquals("task")
        composeRule.onNodeWithTag("child_agent_model_value").assertTextEquals("omp default")
        assertNoTag("child_agent_thinking_value")
        assertNoTag("child_agent_context_window_value")
        assertNoTag("child_agent_detail_summary")
        assertNoTag("child_agent_prompt_toggle")
        assertNoTag("child_agent_tools_toggle")
        assertNoTag("child_agent_threshold_value")
        runOnMain { viewModel.back() }
        waitForTag("settings_child_agent_group_screen")
        runOnMain { viewModel.back() }
        waitForTag("settings_child_agents_screen")
    }
    @Test
    fun unconfiguredCardShowsNotConfiguredAndNoInUsePill() {
        val viewModel = prepare(singleNodeGateway(ompConfigured = false), expectAgents = 6)
        waitForTag("child_agent_group_omp")
        waitForText("Not configured")
        assertNoTag("child_agent_group_radio_omp")
        assertEquals(ChildAgentExecutorIds.BUILTIN, viewModel.uiState.value.childAgentExecutor)
        assertEquals(
            "only the active card carries the in-use pill",
            1,
            composeRule.onAllNodesWithTag("child_agent_group_in_use_list", useUnmergedTree = true)
                .fetchSemanticsNodes().size,
        )
        assertInside("child_agent_group_in_use_list", "child_agent_group_builtin")
        assertNoTag("child_agent_group_status_builtin")
        composeRule.onNode(
            hasTestTag("child_agent_group_status_omp") and hasAnyDescendant(hasText("Not configured")),
            useUnmergedTree = true,
        ).assertExists()
        assertEquals(
            "unconfigured card shares height with in-use card",
            bounds("child_agent_group_builtin").height,
            bounds("child_agent_group_omp").height,
            1f,
        )

        composeRule.onNodeWithTag("child_agent_group_omp").performClick()
        waitForTag("settings_child_agent_group_screen")
        waitForTag("child_agent_group_use")
        composeRule.onNodeWithTag("child_agent_group_use").assertIsNotEnabled()
        composeRule.onNodeWithTag("child_agent_group_use").assertTextEquals("Not configured")
        assertNoTag("child_agent_group_in_use")
        assertSummaryChips("small", listOf("Not configured"))
        assertSummaryChips("good", listOf("Not configured"))
        assertSummaryChips("slow", listOf("Not configured"))
        val small = bounds("child_agent_group_tier_small")
        val good = bounds("child_agent_group_tier_good")
        val slow = bounds("child_agent_group_tier_slow")
        assertEquals("unconfigured tier cards share height", small.height, good.height, 1f)
        assertEquals("unconfigured tier cards share height", good.height, slow.height, 1f)
    }
    @Test
    fun claudeExecutorGroupShowsRawLabelAndUnavailableTier() {
        val claudeAgents = fakeNodeAgents() + fakeClaudeAgent(ChildAgentTier.SMALL)
        val gateway = FakeUiNodeGateway().apply {
            projects = listOf(ProjectInfo("p1", "App", "/work/p1", 0))
            agents = claudeAgents
            agentDetails = claudeAgents.associate { it.id to fakeAgentDetail(it) }
        }
        val viewModel = prepare(gateway, expectAgents = 7)
        waitForTag("child_agent_group_claude")
        waitForText("1 tier · Claude Sonnet")
        waitForText("Executor from the node catalog.")
        assertNoTag("child_agent_group_radio_claude")
        val builtin = bounds("child_agent_group_builtin")
        val omp = bounds("child_agent_group_omp")
        val claude = bounds("child_agent_group_claude")
        assertEquals("claude card shares height", builtin.height, claude.height, 1f)
        assertEquals("claude card shares height", omp.height, claude.height, 1f)
        assertEquals("claude card shares width", builtin.width, claude.width, 1f)
        composeRule.onNode(
            hasTestTag("child_agent_group_status_claude") and hasAnyDescendant(hasText("Configured")),
            useUnmergedTree = true,
        ).assertExists()
        composeRule.onNodeWithTag("child_agent_group_claude").performClick()
        waitForTag("settings_child_agent_group_screen")
        waitForTag("child_agent_group_tier_small")
        composeRule.onNodeWithTag("top_bar_title").assertTextEquals("claude")
        composeRule.onNodeWithTag("child_agent_group_use").assertIsDisplayed()
        assertSummaryChips("small", listOf("Claude Sonnet", "Thinking medium"))
        assertSummaryChips("good", listOf("This node does not provide this tier"))
        assertSummaryChips("slow", listOf("This node does not provide this tier"))
        val small = bounds("child_agent_group_tier_small")
        val good = bounds("child_agent_group_tier_good")
        val slow = bounds("child_agent_group_tier_slow")
        assertEquals("claude tier cards share height", small.height, good.height, 1f)
        assertEquals("claude tier cards share height", good.height, slow.height, 1f)
        composeRule.onNodeWithTag("child_agent_group_use").performClick()
        CollabTestSupport.waitFor("claude selected") {
            viewModel.uiState.value.childAgentExecutor == "claude"
        }
        composeRule.waitForIdle()
        waitForTag("child_agent_group_in_use")
        runOnMain { viewModel.back() }
        waitForTag("settings_child_agents_screen")
        assertInside("child_agent_group_in_use_list", "child_agent_group_claude")
        assertNoTag("child_agent_group_status_claude")
        assertInside("child_agent_group_status_builtin", "child_agent_group_builtin")
    }
    @Test
    fun multiNodeGroupsShowNodeBadgesAndOpenLevelTwoPerNode() {
        val node1 = CollabTestSupport.pairedNode("node-1", "Studio", "device-1", "token-1")
        val node2 = CollabTestSupport.pairedNode("node-2", "Laptop", "device-2", "token-2")
        val projects = listOf(ProjectInfo("p1", "App", "/work/p1", 0))
        val agents = fakeNodeAgents()
        val details = fakeAgentDetails()
        val gateway = FakeUiNodeGateway().apply {
            nodeInfosByNode = mapOf(
                "node-1" to NodeInfo("node-1", "Studio", "0.2.0", "2026-01-01T00:00:00Z"),
                "node-2" to NodeInfo("node-2", "Laptop", "0.2.0", "2026-01-01T00:00:00Z"),
            )
            projectsByNode = mapOf("node-1" to projects, "node-2" to projects)
            agentsByNode = mapOf("node-1" to agents, "node-2" to agents)
            agentDetailsByNode = mapOf("node-1" to details, "node-2" to details)
        }
        assertTrue(runBlocking { app.container.resetForTests(gateway, FakeUiKimiGateway()) })
        runBlocking {
            app.container.stores!!.cache.savePaired(node1)
            app.container.stores!!.cache.savePaired(node2)
        }
        val viewModel = launch(expectAgents = 12)
        CollabTestSupport.waitFor("two nodes synced") {
            val state = viewModel.uiState.value
            state.pairedNodes.size == 2 && state.agents.count { it.nodeId == "node-1" } == 6 &&
                state.agents.count { it.nodeId == "node-2" } == 6
        }
        runOnMain { viewModel.navigate(AppRoute.ChildAgents) }
        waitForTag("settings_child_agents_screen")
        listOf("builtin", "omp").forEach { executor ->
            waitForTag("child_agent_group_$executor")
            waitForTag("child_agent_group_node_${executor}_node-1")
            waitForTag("child_agent_group_node_${executor}_node-2")
        }
        val builtin = bounds("child_agent_group_builtin")
        val omp = bounds("child_agent_group_omp")
        assertEquals("group cards share width", builtin.width, omp.width, 1f)
        assertEquals("group cards share height", builtin.height, omp.height, 1f)
        assertTrue("group cards ordered", builtin.bottom <= omp.top + 1f)
        assertEquals(2, composeRule.onAllNodesWithText("Studio", useUnmergedTree = true).fetchSemanticsNodes().size)
        assertEquals(2, composeRule.onAllNodesWithText("Laptop", useUnmergedTree = true).fetchSemanticsNodes().size)

        // Card body opens the first node's level-2 page; omp is not current so the use button shows.
        composeRule.onNodeWithTag("child_agent_group_omp").performClick()
        waitForTag("settings_child_agent_group_screen")
        assertEquals(AppRoute.ChildAgentGroup("omp", "node-1"), viewModel.uiState.value.route)
        waitForTag("child_agent_group_use")
        runOnMain { viewModel.back() }
        waitForTag("settings_child_agents_screen")

        // The node badge opens level 2 for that specific node; builtin is current (in use).
        composeRule.onNodeWithTag("child_agent_group_node_builtin_node-2").performClick()
        waitForTag("settings_child_agent_group_screen")
        assertEquals(AppRoute.ChildAgentGroup("builtin", "node-2"), viewModel.uiState.value.route)
        composeRule.onNodeWithTag("child_agent_group_node_badge").assertIsDisplayed()
        composeRule.onNodeWithText("Laptop").assertIsDisplayed()
        waitForTag("child_agent_group_in_use")
        listOf("small", "good", "slow").forEach { tier ->
            waitForTag("child_agent_group_tier_$tier")
        }
        composeRule.onNodeWithTag("child_agent_group_tier_good").performClick()
        waitForTag("settings_child_agent_detail_screen")
        assertEquals(AppRoute.ChildAgentDetail("good", "node-2"), viewModel.uiState.value.route)
        waitForTag("child_agent_detail_node_badge")
        runOnMain { viewModel.back() }
        waitForTag("settings_child_agent_group_screen")
        assertEquals(AppRoute.ChildAgentGroup("builtin", "node-2"), viewModel.uiState.value.route)
        runOnMain { viewModel.back() }
        waitForTag("settings_child_agents_screen")
        assertEquals(AppRoute.ChildAgents, viewModel.uiState.value.route)
    }

    private fun singleNodeGateway(ompConfigured: Boolean) = FakeUiNodeGateway().apply {
        projects = listOf(ProjectInfo("p1", "App", "/work/p1", 0))
        agents = fakeNodeAgents(ompConfigured)
        agentDetails = fakeAgentDetails(ompConfigured)
    }
    private fun prepare(
        gateway: FakeUiNodeGateway,
        expectAgents: Int,
        navigate: AppRoute = AppRoute.ChildAgents,
    ): CollabViewModel {
        assertTrue(runBlocking { app.container.resetForTests(gateway, FakeUiKimiGateway()) })
        runBlocking { app.container.stores!!.cache.savePaired(CollabTestSupport.pairedNode()) }
        val viewModel = launch(expectAgents)
        runOnMain { viewModel.navigate(navigate) }
        if (navigate == AppRoute.ChildAgents) waitForTag("settings_child_agents_screen")
        return viewModel
    }
    private fun launch(expectAgents: Int): CollabViewModel {
        val launched = ActivityScenario.launch(MainActivity::class.java)
        scenario = launched
        val ref = java.util.concurrent.atomic.AtomicReference<CollabViewModel>()
        launched.onActivity { activity ->
            ref.set(ViewModelProvider(activity)[CollabViewModel::class.java])
        }
        val viewModel = requireNotNull(ref.get())
        CollabTestSupport.waitFor("ui loaded with catalog") {
            val state = viewModel.uiState.value
            !state.loading && state.pairedNodes.isNotEmpty() && state.agents.size >= expectAgents
        }
        composeRule.waitForIdle()
        return viewModel
    }
}
