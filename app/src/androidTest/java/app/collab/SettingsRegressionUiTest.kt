package app.collab

import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.assertTextContains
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
import app.collab.data.SyncCursor
import app.collab.model.AgentSettings
import app.collab.model.ChildProfile
import app.collab.model.DEFAULT_AGENT_PROMPT
import app.collab.model.ModelInfo
import app.collab.model.ProjectInfo
import app.collab.model.WorkerSnapshot
import app.collab.provider.ProviderCatalog
import java.util.concurrent.atomic.AtomicReference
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

    private val model = ModelInfo(
        alias = "kimi",
        name = "Kimi K2",
        provider = "kimi",
        modelId = "k2",
        efforts = listOf("low", "high"),
        defaultEffort = "high",
    )
    private val project = ProjectInfo(id = "proj", name = "Collab App")
    private val profile = ChildProfile(
        id = "p1",
        slug = "builder",
        name = "Builder",
        intendedUse = "Implementation",
        prompt = "Write code carefully",
        modelAlias = "kimi",
        effort = "low",
        revision = 2,
        archived = false,
    )
    private val worker = WorkerSnapshot(
        id = "w1",
        projectId = "proj",
        profileId = "p1",
        profileRevision = 2,
        name = "Builder",
        modelAlias = "kimi",
        modelName = "Kimi K2",
        effort = "high",
        brief = "Fix bug",
        status = "running",
        currentActivity = "Editing files",
        turn = 3,
        createdAt = 1000,
        updatedAt = 2000,
        result = "Partial result",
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
        launchAndWait { it.pairedNode == null }

        openFunctions()
        composeRule.onNodeWithTag("function_item_settings").performClick()
        waitForTag("settings_screen")
        composeRule.onNodeWithTag("settings_large_models").performClick()
        waitForTag("large_models_screen")
        composeRule.onNodeWithTag("provider_row_kimi").performClick()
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
    fun profileRevisionConflictRefreshesRevisionAndRetriesSave() {
        val gateway = FakeUiNodeGateway().apply {
            projects = listOf(project)
            models = listOf(model)
            profiles = listOf(profile)
        }
        assertTrue(runBlocking { app.container.resetForTests(gateway, FakeUiKimiGateway()) })
        runBlocking {
            val stores = app.container.stores!!
            stores.cache.replaceSnapshot(
                projects = listOf(project),
                models = listOf(model),
                profiles = listOf(profile),
                workers = emptyList(),
                cursor = SyncCursor(epoch = "e-ui", lastSeq = 0, headSeq = 0),
            )
            stores.cache.savePaired(CollabTestSupport.pairedNode())
        }
        launchAndWait { it.profiles.isNotEmpty() && it.pairedNode != null }

        openFunctions()
        composeRule.onNodeWithTag("function_item_settings").performClick()
        waitForTag("settings_screen")
        composeRule.onNodeWithTag("settings_agent").performClick()
        waitForTag("settings_agents_screen")
        composeRule.onNodeWithTag("agent_row_children").performClick()
        waitForTag("settings_child_agents_screen")
        waitForTag("profile_row_p1")
        composeRule.onNodeWithTag("profile_row_p1").performClick()
        waitForTag("child_profile_edit_screen")
        waitForInput("profile_name_input", "Builder")

        gateway.profileConflictsRemaining = 1
        composeRule.onNodeWithTag("profile_effort_field").performScrollTo().performClick()
        waitForTag("profile_effort_field:option:high")
        composeRule.onNodeWithTag("profile_effort_field:option:high").performClick()
        composeRule.waitForIdle()
        composeRule.onNodeWithTag("profile_save_button").performScrollTo()
        composeRule.onNodeWithTag("profile_save_button").performClick()
        CollabTestSupport.waitFor("conflicting save attempt") { gateway.profileWrites.size == 1 }
        waitForText("Revision 3")

        composeRule.onNodeWithTag("profile_save_button").performScrollTo()
        composeRule.onNodeWithTag("profile_save_button").performClick()
        CollabTestSupport.waitFor("retried save") { gateway.profileWrites.size == 2 }
        waitForTag("settings_child_agents_screen")
        val writes = gateway.profileWrites.toList()
        assertEquals(2, writes[0].revision)
        assertEquals("fresh revision from conflict sync", 3, writes[1].revision)
        assertEquals("high", writes[1].effort)
        assertEquals(4, gateway.profiles.first { it.id == "p1" }.revision)
    }

    @Test
    fun workerSteerAndAgentEffortSurviveActivityRecreation() {
        val gateway = FakeUiNodeGateway().apply {
            projects = listOf(project)
            models = listOf(model)
            profiles = listOf(profile)
            workers = listOf(worker)
        }
        assertTrue(runBlocking { app.container.resetForTests(gateway, FakeUiKimiGateway()) })
        runBlocking {
            val stores = app.container.stores!!
            stores.cache.replaceSnapshot(
                projects = listOf(project),
                models = listOf(model),
                profiles = listOf(profile),
                workers = listOf(worker),
                cursor = SyncCursor(epoch = "e-ui", lastSeq = 0, headSeq = 0),
            )
            stores.cache.savePaired(CollabTestSupport.pairedNode())
        }
        launchAndWait { it.workers.isNotEmpty() }

        runOnMain { viewModel.navigate(AppRoute.WorkerDetail("w1")) }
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
        // The Chat prompt is the built-in read-only text: there is no editable field, even
        // after expanding the full prompt.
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
        launchAndWait { it.pairedNode == null }

        openFunctions()
        composeRule.onNodeWithTag("function_item_settings").performClick()
        waitForTag("settings_screen")
        composeRule.onNodeWithTag("settings_agent").performClick()
        waitForTag("settings_agents_screen")
        waitForText("Synced from Agent Node")
        waitForText("No profiles · pair an Agent Node")
        waitForText("Not paired")
        waitForText("Not signed in")
        assertTrue(
            "Agent card footer strip must be removed",
            composeRule.onAllNodesWithTag("agent_sign_in_row").fetchSemanticsNodes().isEmpty() &&
                composeRule.onAllNodesWithTag("agent_children_sync_now")
                    .fetchSemanticsNodes().isEmpty() &&
                composeRule.onAllNodesWithText("Not signed in — this agent cannot run", substring = true)
                    .fetchSemanticsNodes().isEmpty(),
        )
        composeRule.onNodeWithTag("agent_row_director").performClick()
        waitForTag("settings_agent_screen")
        composeRule.onNodeWithTag("agent_model_sign_in").assertIsDisplayed()
        composeRule.onNodeWithTag("top_bar_back").performClick()
        waitForTag("settings_agents_screen")
        composeRule.onNodeWithTag("agent_row_children").performClick()
        waitForTag("settings_child_agents_screen")
        waitForText("Pair an Agent Node to load and edit child agent profiles synced from it.")
        composeRule.onNodeWithTag("child_agents_new").assertIsNotEnabled()
        composeRule.onNodeWithTag("child_agents_refresh").assertIsEnabled()
        assertTrue(
            "Unpaired child agents must not show chat provider sign-in state",
            composeRule.onAllNodesWithText("Signed in", substring = true)
                .fetchSemanticsNodes().isEmpty(),
        )
    }

    @Test
    fun contextThresholdRowStacksLabelAboveInputAndAutoSaves() {
        val gateway = FakeUiNodeGateway().apply {
            projects = listOf(project)
            models = listOf(model)
            profiles = listOf(profile)
        }
        assertTrue(runBlocking { app.container.resetForTests(gateway, FakeUiKimiGateway()) })
        runBlocking {
            val stores = app.container.stores!!
            stores.cache.replaceSnapshot(
                projects = listOf(project),
                models = listOf(model),
                profiles = listOf(profile),
                workers = emptyList(),
                cursor = SyncCursor(epoch = "e-ui", lastSeq = 0, headSeq = 0),
            )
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

        composeRule.onNodeWithTag("agent_threshold_input").performTextReplacement("99")
        waitForText("Enter a whole number from 10 to 95")
        assertEquals(50, viewModel.uiState.value.agentSettings.contextThresholdPercent)
        composeRule.onNodeWithTag("agent_threshold_input").performTextReplacement("62")
        CollabTestSupport.waitFor("threshold autosave") {
            viewModel.uiState.value.agentSettings.contextThresholdPercent == 62
        }
        composeRule.waitForIdle()
        waitForText("Compacts older context at 62%")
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

    private fun closeScenario() {
        runCatching { scenario?.close() }
        scenario = null
    }

    private fun openFunctions() {
        composeRule.onNodeWithTag("composer_functions_button").performClick()
        waitForTag("function_sheet")
    }

    private fun waitForTag(tag: String) {
        composeRule.waitUntil(10_000) {
            composeRule.onAllNodesWithTag(tag).fetchSemanticsNodes().isNotEmpty()
        }
        composeRule.waitForIdle()
    }

    private fun waitForText(text: String) {
        composeRule.waitUntil(10_000) {
            composeRule.onAllNodesWithText(text, substring = true, useUnmergedTree = true)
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

    private fun runOnMain(block: () -> Unit) {
        scenario?.onActivity { block() } ?: block()
    }
}
