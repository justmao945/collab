package app.collab

import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.assertTextContains
import androidx.compose.ui.test.assertTextEquals
import androidx.compose.ui.test.junit4.createEmptyComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.performTextReplacement
import androidx.lifecycle.ViewModelProvider
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import app.collab.model.AgentSettings
import app.collab.model.ChildAgentExecutorIds
import app.collab.model.DEFAULT_AGENT_PROMPT
import app.collab.model.ProjectInfo
import app.collab.model.WorkerSummary
import app.collab.provider.ProviderCatalog
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class SettingsRegressionUiTest {
    @get:Rule
    val composeRule = createEmptyComposeRule()

    private lateinit var app: CollabApplication
    private lateinit var viewModel: CollabViewModel
    private var scenario: ActivityScenario<MainActivity>? = null

    private val project = ProjectInfo(id = "proj", name = "Collab App", root = "/work", activeWorkers = 1)
    private val worker = WorkerSummary(
        id = "w1",
        name = "Builder",
        title = "Builder",
        projectId = "proj",
        projectName = "Collab App",
        profileId = "p1",
        profileName = "Builder",
        modelAlias = "kimi",
        modelName = "Kimi K2",
        effort = "high",
        status = "running",
        currentActivity = "Editing files",
        turn = 3,
        createdAt = 1000,
        updatedAt = 2000,
    )

    @Before
    fun setUp() {
        app = CollabTestSupport.app()
        CollabTestSupport.grantPermissions()
    }

    @After
    fun tearDown() {
        closeScenario()
        runCatching { runBlocking { app.container.closeForTests() } }
    }

    @Test
    fun largeModelsBlankSaveIsDisabledAndMissingKeyTestIsLocalized() {
        assertTrue(runBlocking { app.container.resetForTests(FakeUiNodeGateway(), FakeUiKimiGateway()) })
        launchAndWait { it.pairedNodes.isEmpty() }

        openFunctions()
        composeRule.onNodeWithTag("function_item_settings").performClick()
        waitForTag("settings_screen")
        composeRule.onNodeWithTag("settings_large_models").performClick()
        waitForTag("large_models_screen")
        assertTrue(
            "Models is providers-only; Chat settings live under Agents",
            composeRule.onAllNodesWithTag("agent_row_director").fetchSemanticsNodes().isEmpty(),
        )
        composeRule.onNodeWithTag("provider_row_kimi").performScrollTo().performClick()
        waitForTag("provider_detail_screen")
        waitForTag("kimi_key_input")
        composeRule.onNodeWithTag("kimi_save_button").assertIsNotEnabled()

        composeRule.onNodeWithTag("kimi_test_button").performClick()
        waitForText("Enter or save an API key first.")
        composeRule.onNodeWithText("Enter or save an API key first.").assertIsDisplayed()
        assertTrue(
            "missing-key test must not leak raw fallback error",
            composeRule.onAllNodesWithText("Connection test failed", substring = true)
                .fetchSemanticsNodes().isEmpty(),
        )

        composeRule.onNodeWithTag("kimi_key_input").performTextInput("sk-local-test")
        composeRule.waitForIdle()
        composeRule.onNodeWithTag("kimi_save_button").assertIsEnabled().performClick()
        CollabTestSupport.waitFor("key saved") {
            viewModel.uiState.value.providerKeyPresent[ProviderCatalog.KIMI_CODE] == true
        }
        composeRule.waitForIdle()
        composeRule.onNodeWithTag("kimi_clear_input").performClick()
        composeRule.waitForIdle()
        composeRule.onNodeWithTag("kimi_save_button").assertIsEnabled().performClick()
        CollabTestSupport.waitFor("key cleared") {
            viewModel.uiState.value.providerKeyPresent[ProviderCatalog.KIMI_CODE] != true
        }
        composeRule.waitForIdle()
        composeRule.onNodeWithTag("kimi_save_button").assertIsNotEnabled()
        assertTrue("clear empties key field", inputText("kimi_key_input").isEmpty())
    }

    @Test
    fun builtInChildAgentsAreReadOnlyFromNode() {
        val gateway = FakeUiNodeGateway().apply {
            projects = listOf(project)
            agents = fakeNodeAgents()
            agentDetails = fakeAgentDetails()
        }
        assertTrue(runBlocking { app.container.resetForTests(gateway, FakeUiKimiGateway()) })
        runBlocking { app.container.stores!!.cache.savePaired(CollabTestSupport.pairedNode()) }
        launchAndWait { it.agents.any { agent -> agent.id == "small" } && it.pairedNodes.isNotEmpty() }

        openFunctions()
        composeRule.onNodeWithTag("function_item_settings").performClick()
        waitForTag("settings_screen")
        composeRule.onNodeWithTag("settings_agent").performClick()
        waitForTag("settings_agents_screen")
        composeRule.onNodeWithTag("agent_row_director").assertIsDisplayed()
        composeRule.onNodeWithTag("agent_row_scheduled").assertIsDisplayed()
        composeRule.onNodeWithTag("agent_row_children").performClick()
        waitForTag("settings_child_agents_screen")
        waitForTag("child_agent_group_builtin")
        waitForTag("child_agent_group_omp")
        composeRule.onNodeWithText("Built-in agent").assertIsDisplayed()
        composeRule.onNodeWithText("omp agent").assertIsDisplayed()
        composeRule.onAllNodesWithText("DeepSeek V4.1 Flash", substring = true)
            .fetchSemanticsNodes().isNotEmpty()
        assertTrue(
            "read-only built-in agents have no create control",
            composeRule.onAllNodesWithTag("child_agents_new").fetchSemanticsNodes().isEmpty(),
        )
        val beforeRefresh = gateway.calls.count { it == "getAgents" }
        composeRule.onNodeWithTag("child_agents_refresh").performClick()
        CollabTestSupport.waitFor("manual refresh fetches agents") {
            gateway.calls.count { it == "getAgents" } > beforeRefresh
        }
        composeRule.onNodeWithTag("child_agent_group_builtin").performClick()
        waitForTag("settings_child_agent_group_screen")
        waitForTag("child_agent_group_tier_small")
        waitForTag("child_agent_group_tier_good")
        waitForTag("child_agent_group_tier_slow")
        composeRule.onNodeWithText("Small").assertIsDisplayed()
        composeRule.onNodeWithText("Single-step tasks").assertIsDisplayed()
        composeRule.onNodeWithTag("child_agent_group_tier_small").performClick()
        waitForTag("settings_child_agent_detail_screen")
        waitForTag("child_agent_detail_summary")
        waitForText("Quick mechanical", substring = true)
        waitForText("Compacts older context at 50%", substring = true)
        waitForText("Fixed by the Node runtime for child agents at 50%", substring = true)
        composeRule.onNodeWithTag("child_agent_status", useUnmergedTree = true)
            .assertIsDisplayed()
        composeRule.onNodeWithTag("child_agent_effort_low").assertIsSelected()
        composeRule.onNodeWithTag("child_agent_threshold_value").assertTextEquals("50%")
        composeRule.onNodeWithTag("child_agent_prompt_toggle").performClick()
        waitForText("Built-in read-only child agent prompt.")
        composeRule.onNodeWithTag("child_agent_prompt_text")
            .assertTextContains("Built-in read-only child agent prompt.")
        composeRule.onNodeWithTag("child_agent_tools_toggle").performScrollTo().performClick()
        waitForTag("child_agent_tools_list")
        waitForText("Read a file")
        assertTrue(
            "read-only agent detail never shows edit/archive/autosave/threshold controls",
            listOf(
                "profile_save_button", "child_profile_edit_screen", "agent_autosave",
                "agent_autosave_retry", "agent_threshold_input", "agent_threshold_field",
                "agent_model_route", "agent_model_sign_in", "child_agent_threshold_input",
                "child_agent_effort_input",
            ).all { tag -> composeRule.onAllNodesWithTag(tag).fetchSemanticsNodes().isEmpty() } &&
                composeRule.onAllNodesWithText("Archive").fetchSemanticsNodes().isEmpty() &&
                composeRule.onAllNodesWithText("Edit").fetchSemanticsNodes().isEmpty(),
        )
        composeRule.onNodeWithTag("top_bar_back").performClick()
        waitForTag("settings_child_agent_group_screen")
        composeRule.onNodeWithTag("top_bar_back").performClick()
        waitForTag("settings_child_agents_screen")

        // Selecting omp for all tiers persists locally from its agent page; omp detail shows reported config.
        composeRule.onNodeWithTag("child_agent_group_omp").performClick()
        waitForTag("settings_child_agent_group_screen")
        waitForTag("child_agent_group_use")
        composeRule.onNodeWithTag("child_agent_group_use").performClick()
        CollabTestSupport.waitFor("executor switched to omp") {
            viewModel.uiState.value.childAgentExecutor == ChildAgentExecutorIds.OMP
        }
        composeRule.waitForIdle()
        waitForTag("child_agent_group_in_use")
        waitForText("Role smol")
        composeRule.onNodeWithTag("child_agent_group_tier_small").performClick()
        waitForTag("settings_child_agent_detail_screen")
        waitForTag("child_agent_detail_node_badge")
        waitForTag("child_agent_role_value")
        composeRule.onNodeWithTag("child_agent_role_value").assertTextEquals("smol")
        waitForTag("child_agent_model_value")
        composeRule.onNodeWithTag("child_agent_model_value")
            .assertTextEquals("Kimi Code · Kimi K3.2 Flash")
        waitForTag("child_agent_thinking_value")
        composeRule.onNodeWithTag("child_agent_thinking_value").assertTextEquals("high")
        waitForTag("child_agent_context_window_value")
        composeRule.onNodeWithTag("child_agent_context_window_value").assertTextEquals("1M")
        assertTrue(
            "omp detail never shows prompt, tools or threshold",
            listOf(
                "child_agent_detail_summary",
                "child_agent_prompt_toggle",
                "child_agent_tools_toggle",
                "child_agent_threshold_value",
                "child_agent_effort_low", "child_agent_reset_model_override",
            ).all { tag -> composeRule.onAllNodesWithTag(tag).fetchSemanticsNodes().isEmpty() },
        )
        composeRule.onNodeWithTag("top_bar_back").performClick()
        waitForTag("settings_child_agent_group_screen")
        assertTrue("no profile write API calls", gateway.calls.none { it.contains("Profile") })
    }

    @Test
    fun workerSteerAndAgentEffortSurviveActivityRecreation() {
        val gateway = FakeUiNodeGateway().apply {
            projects = listOf(project)
            agents = fakeNodeAgents()
            workers = listOf(worker)
        }
        assertTrue(runBlocking { app.container.resetForTests(gateway, FakeUiKimiGateway()) })
        runBlocking { app.container.stores!!.cache.savePaired(CollabTestSupport.pairedNode()) }
        launchAndWait { it.workers.isNotEmpty() }

        runOnMain { viewModel.navigate(AppRoute.WorkerDetail("w1", CollabTestSupport.TEST_NODE_ID)) }
        waitForTag("worker_detail_screen")
        composeRule.onNodeWithTag("worker_detail_steer_input").performTextInput("Keep steering draft")
        composeRule.waitForIdle()
        scenario!!.recreate()
        attachViewModel()
        waitForTag("worker_detail_screen")
        waitForInput("worker_detail_steer_input", "Keep steering draft")

        runOnMain { viewModel.navigate(AppRoute.Agent) }
        waitForTag("settings_agent_screen")
        waitForTag("agent_prompt_toggle")
        composeRule.onNodeWithTag("agent_prompt_toggle").performScrollTo().performClick()
        composeRule.waitForIdle()
        waitForTag("agent_prompt_text")
        composeRule.onNodeWithTag("agent_prompt_text").assertTextContains(DEFAULT_AGENT_PROMPT)
        assertTrue(
            "Expanded agent prompt must stay read-only",
            composeRule.onAllNodesWithTag("agent_prompt_input").fetchSemanticsNodes().isEmpty(),
        )
        composeRule.onNodeWithTag("agent_tools_toggle").performScrollTo().performClick()
        composeRule.waitForIdle()
        waitForTag("agent_tools_list")
        composeRule.onNodeWithTag("agent_effort_max").performScrollTo().performClick()
        CollabTestSupport.waitFor("effort autosaved") {
            viewModel.uiState.value.agentSettings.effort == "max"
        }
        composeRule.waitForIdle()
        scenario!!.recreate()
        attachViewModel()
        waitForTag("settings_agent_screen")
        composeRule.onNodeWithTag("agent_effort_max").assertIsSelected()
        composeRule.onNodeWithTag("agent_prompt_text").assertTextContains(DEFAULT_AGENT_PROMPT)
    }

    @Test
    fun unpairedChildAgentsStateClarifiesRemoteNodeSource() {
        assertTrue(runBlocking { app.container.resetForTests(FakeUiNodeGateway(), FakeUiKimiGateway()) })
        launchAndWait { it.pairedNodes.isEmpty() }

        openFunctions()
        composeRule.onNodeWithTag("function_item_settings").performClick()
        waitForTag("settings_screen")
        composeRule.onNodeWithTag("settings_agent").performClick()
        waitForTag("settings_agents_screen")
        composeRule.onNodeWithTag("agent_row_director").assertIsDisplayed()
        composeRule.onNodeWithTag("agent_row_children").performClick()
        waitForTag("settings_child_agents_screen")
        waitForText("Pair a node in Capabilities to load its child-agent tiers.")
        waitForText("Add an Agent Node by pairing with the QR code shown by collab-node on your computer.", substring = true)
        waitForText("Not paired")
        assertTrue(
            "read-only unpaired child list has no create control",
            composeRule.onAllNodesWithTag("child_agents_new").fetchSemanticsNodes().isEmpty(),
        )
        composeRule.onNodeWithTag("child_agents_refresh").assertIsEnabled()
        assertTrue(
            "Unpaired child agents must not show chat provider sign-in state",
            composeRule.onAllNodesWithText("Signed in", substring = true)
                .fetchSemanticsNodes().isEmpty(),
        )
        composeRule.onNodeWithTag("top_bar_back").performClick()
        waitForTag("settings_agents_screen")
        composeRule.onNodeWithTag("agent_row_director").performClick()
        waitForTag("settings_agent_screen")
        composeRule.onNodeWithTag("agent_key_status", useUnmergedTree = true).assertIsDisplayed()
        assertTrue(
            "the not-signed-in footer and sign-in shortcut are removed",
            composeRule.onAllNodesWithTag("agent_model_sign_in").fetchSemanticsNodes().isEmpty() &&
                composeRule.onAllNodesWithText("Not signed in — this agent cannot run")
                    .fetchSemanticsNodes().isEmpty(),
        )
    }

    @Test
    fun contextThresholdRowStacksLabelAboveInputAndAutoSaves() {
        assertTrue(runBlocking { app.container.resetForTests(FakeUiNodeGateway(), FakeUiKimiGateway()) })
        runBlocking {
            val stores = app.container.stores!!
            stores.cache.savePaired(CollabTestSupport.pairedNode())
            stores.settings.saveAgentSettings(
                AgentSettings(effort = "high", contextThresholdPercent = 50),
            )
        }
        launchAndWait { it.agentSettings.contextThresholdPercent == 50 }

        openFunctions()
        composeRule.onNodeWithTag("function_item_settings").performClick()
        waitForTag("settings_screen")
        composeRule.onNodeWithTag("settings_agent").performClick()
        waitForTag("settings_agents_screen")
        composeRule.onNodeWithTag("agent_row_director").performClick()
        waitForTag("settings_agent_screen")
        waitForTag("agent_threshold_input")
        composeRule.onNodeWithTag("agent_threshold_input").performScrollTo()
        val labelBounds = composeRule.onNodeWithTag("agent_threshold_label")
            .fetchSemanticsNode().boundsInRoot
        val fieldBounds = composeRule.onNodeWithTag("agent_threshold_field")
            .fetchSemanticsNode().boundsInRoot
        val inputBounds = composeRule.onNodeWithTag("agent_threshold_input")
            .fetchSemanticsNode().boundsInRoot
        assertTrue(
            "Threshold label must sit above the numeric input",
            labelBounds.bottom <= inputBounds.top + 1f,
        )
        assertTrue(
            "Threshold field must span the card width",
            fieldBounds.width >= labelBounds.width * 1.5f,
        )
        assertTrue(
            "Threshold input must use the field width",
            inputBounds.width >= fieldBounds.width * 0.7f,
        )

        assertTrue(
            "obsolete auto-save label/row must be gone",
            composeRule.onAllNodesWithText("Changes save automatically").fetchSemanticsNodes().isEmpty() &&
                composeRule.onAllNodesWithTag("agent_autosave").fetchSemanticsNodes().isEmpty(),
        )
        composeRule.onNodeWithTag("agent_threshold_input").performTextReplacement("99")
        waitForText("Enter a whole number from 10 to 95")
        assertEquals(50, viewModel.uiState.value.agentSettings.contextThresholdPercent)
        composeRule.onNodeWithTag("agent_threshold_input").performTextReplacement("62")
        CollabTestSupport.waitFor("threshold autosave") {
            viewModel.uiState.value.agentSettings.contextThresholdPercent == 62
        }
        composeRule.waitForIdle()
        waitForText("Compacts older context at 62%", substring = true)
        assertTrue(
            "Threshold hint must show the trigger token estimate",
            composeRule.onAllNodesWithText("tokens)", substring = true)
                .fetchSemanticsNodes().isNotEmpty(),
        )
    }

    private fun launchAndWait(ready: (CollabUiState) -> Boolean = { true }) {
        val launched = ActivityScenario.launch(MainActivity::class.java)
        scenario = launched
        attachViewModel()
        CollabTestSupport.waitFor("ui loaded") {
            !viewModel.uiState.value.loading && ready(viewModel.uiState.value)
        }
        composeRule.waitForIdle()
    }

    private fun attachViewModel() {
        val current = requireNotNull(scenario)
        current.onActivity { activity ->
            activity.window.clearFlags(android.view.WindowManager.LayoutParams.FLAG_SECURE)
            viewModel = ViewModelProvider(activity)[CollabViewModel::class.java]
        }
        CollabTestSupport.waitFor("view model loaded") { !viewModel.uiState.value.loading }
        composeRule.waitForIdle()
    }

    private fun openFunctions() {
        composeRule.onNodeWithTag("composer_functions_button").performClick()
        waitForTag("function_sheet")
    }

    private fun closeScenario() {
        runCatching { scenario?.close() }
        scenario = null
    }

    private fun runOnMain(block: () -> Unit) {
        scenario?.onActivity { block() } ?: block()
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

    private fun waitForInput(tag: String, expected: String) {
        composeRule.waitUntil(10_000) {
            runCatching { inputText(tag) == expected }.getOrDefault(false)
        }
        composeRule.waitForIdle()
    }

    private fun inputText(tag: String): String {
        val node = composeRule.onNodeWithTag(tag).fetchSemanticsNode()
        return node.config.getOrNull(SemanticsProperties.EditableText)?.text
            ?: node.config.getOrNull(SemanticsProperties.Text)?.joinToString("") { it.text }
            ?: ""
    }
}
