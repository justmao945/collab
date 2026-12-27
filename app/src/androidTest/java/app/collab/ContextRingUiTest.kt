package app.collab

import androidx.compose.ui.semantics.ProgressBarRangeInfo
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.assertContentDescriptionEquals
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertTextEquals
import androidx.compose.ui.test.junit4.createEmptyComposeRule
import androidx.compose.ui.test.longClick
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.performTextReplacement
import androidx.compose.ui.test.performTouchInput
import androidx.lifecycle.ViewModelProvider
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import app.collab.model.AgentSettings
import app.collab.model.ModelCompletion
import app.collab.model.TokenUsage
import app.collab.model.WorkerSummary
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class ContextRingUiTest {
    @get:Rule
    val composeRule = createEmptyComposeRule()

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

    private fun hasTag(tag: String, unmerged: Boolean = false): Boolean =
        composeRule.onAllNodesWithTag(tag, useUnmergedTree = unmerged).fetchSemanticsNodes().isNotEmpty()

    private fun waitForTag(tag: String) {
        composeRule.waitUntil(10_000) { hasTag(tag) }
        composeRule.waitForIdle()
    }

    private fun waitGone(tag: String) {
        composeRule.waitUntil(10_000) { !hasTag(tag) }
        composeRule.waitForIdle()
    }

    private fun assertStateDescription(tag: String, expected: String) {
        composeRule.onNodeWithTag(tag).assert(
            SemanticsMatcher.expectValue(SemanticsProperties.StateDescription, expected),
        )
    }

    private fun assertProgress(tag: String, expected: ProgressBarRangeInfo) {
        composeRule.onNodeWithTag(tag, useUnmergedTree = true).assert(
            SemanticsMatcher.expectValue(SemanticsProperties.ProgressBarRangeInfo, expected),
        )
    }

    private fun launchChat(): CollabViewModel {
        val launched = ActivityScenario.launch(MainActivity::class.java)
        scenario = launched
        val ref = AtomicReference<CollabViewModel>()
        launched.onActivity { activity ->
            ref.set(ViewModelProvider(activity)[CollabViewModel::class.java])
        }
        val viewModel = requireNotNull(ref.get())
        CollabTestSupport.waitFor("chat loaded") { !viewModel.uiState.value.loading }
        composeRule.waitForIdle()
        return viewModel
    }

    @Test
    fun contextPanelUsesCraftHierarchyAndOpenCloseKeepsSendSemantics() {
        val kimi = FakeUiKimiGateway().apply {
            enqueue(
                ModelCompletion(
                    content = "Measured answer",
                    reasoning = null,
                    toolCalls = emptyList(),
                    usage = TokenUsage(promptTokens = 262_144, completionTokens = 8, totalTokens = 262_152),
                    finishReason = "stop",
                ),
            )
        }
        assertTrue(runBlocking { app.container.resetForTests(FakeUiNodeGateway(), kimi) })
        runBlocking {
            app.container.stores!!.settings.saveApiKey("test-director-key")
            app.container.stores!!.settings.saveAgentSettings(AgentSettings())
        }
        val viewModel = launchChat()

        assertFalse("no fake usage ring", hasTag("composer_context_ring", unmerged = true))
        assertFalse("inactive task state has no ring", hasTag("composer_task_progress", unmerged = true))
        assertStateDescription("composer_functions_button", "No active tasks")
        composeRule.onNodeWithTag("composer_functions_button").assertContentDescriptionEquals("Open functions")
        composeRule.onNodeWithTag("composer_action_button").assertContentDescriptionEquals(
            "Send message, Long-press for context breakdown",
        )

        // Blank-draft long press opens the inline sheet without sending anything.
        composeRule.onNodeWithTag("composer_action_button").performTouchInput { longClick() }
        waitForTag("context_detail_panel")
        composeRule.onNodeWithTag("context_detail_dialog").assertIsDisplayed()
        composeRule.onNodeWithTag("context_detail_dialog").assertContentDescriptionEquals("Context breakdown")
        composeRule.onNodeWithTag("context_detail_empty").assertIsDisplayed()
        composeRule.onNodeWithText("No context statistics yet").assertIsDisplayed()
        assertFalse(hasTag("context_detail_used_tokens"))
        assertFalse("old close button is gone", hasTag("context_detail_close"))
        composeRule.onNodeWithTag("context_detail_scrim")
            .assertContentDescriptionEquals("Close context breakdown")
        assertTrue(viewModel.uiState.value.timeline.isEmpty() && !viewModel.uiState.value.directorActive)

        // Tapping the scrim dismisses the inline sheet.
        composeRule.onNodeWithTag("context_detail_scrim").performClick()
        waitGone("context_detail_panel")

        // A second long press toggles it closed; no timeline row is created.
        composeRule.onNodeWithTag("composer_action_button").performTouchInput { longClick() }
        waitForTag("context_detail_panel")
        composeRule.onNodeWithTag("composer_action_button").performTouchInput { longClick() }
        waitGone("context_detail_panel")
        assertTrue(viewModel.uiState.value.timeline.isEmpty() && !viewModel.uiState.value.directorActive)

        composeRule.onNodeWithTag("composer_input").performTextInput("Measure context usage")
        composeRule.onNodeWithTag("composer_action_button").performTouchInput { longClick() }
        waitForTag("context_detail_panel")
        assertTrue("long press keeps draft and does not send", !viewModel.uiState.value.directorActive)
        composeRule.onNodeWithTag("composer_input").assertTextEquals("Measure context usage")

        // Short press with a draft still sends and closes the panel.
        composeRule.onNodeWithTag("composer_action_button").performClick()
        waitGone("context_detail_panel")
        CollabTestSupport.waitFor("usage recorded") { viewModel.uiState.value.lastPromptTokens == 262_144L }
        CollabTestSupport.waitFor("answer persisted") {
            viewModel.uiState.value.timeline.any { it.content == "Measured answer" }
        }
        composeRule.waitForIdle()
        assertTrue("context ring appears with real usage", hasTag("composer_context_ring", unmerged = true))
        composeRule.onNodeWithTag("composer_action_button").assertContentDescriptionEquals(
            "Send message, Context usage: 50% (262144 / 524288 tokens), Long-press for context breakdown",
        )

        composeRule.onNodeWithTag("composer_action_button").performTouchInput { longClick() }
        waitForTag("context_detail_panel")
        composeRule.onNodeWithTag("context_detail_used_window").assertTextEquals("262k / 1M tokens")
        composeRule.onNodeWithTag("context_detail_threshold").assertTextEquals("Threshold 524k · 50% used")
        composeRule.onNodeWithTag("context_detail_used_tokens").assertTextEquals("262k")
        composeRule.onNodeWithTag("context_detail_used_percent").assertTextEquals("50%")
        composeRule.onNodeWithTag("context_detail_remaining").assertTextEquals("262k")
        composeRule.onNodeWithTag("context_detail_remaining_percent").assertTextEquals("50%")
        composeRule.onNodeWithTag("context_detail_note")
            .assertTextEquals("Based on the latest provider prompt-token report")
        composeRule.onNodeWithTag("context_detail_usage_bar")
            .assert(SemanticsMatcher.expectValue(
                SemanticsProperties.ProgressBarRangeInfo,
                ProgressBarRangeInfo(0.5f, 0f..1f),
            ))
        assertFalse(hasTag("context_detail_empty"))

        // Typing dismisses the sheet just like Craft's panel.
        composeRule.onNodeWithTag("composer_input").performTextReplacement("Measure context usage next")
        waitGone("context_detail_panel")
        composeRule.onNodeWithTag("composer_input").assertTextEquals("Measure context usage next")
    }

    @Test
    fun appsRingShowsTodoFractionAndCompleteState() {
        assertTrue(runBlocking { app.container.resetForTests(FakeUiNodeGateway(), FakeUiKimiGateway()) })
        val first = runBlocking { app.container.stores!!.todos.add("Draft plan") }
        val second = runBlocking { app.container.stores!!.todos.add("Ship build") }
        val viewModel = launchChat()
        CollabTestSupport.waitFor("plan loaded") { viewModel.uiState.value.todo.size == 2 }
        composeRule.waitForIdle()

        assertTrue(hasTag("composer_task_progress", unmerged = true))
        assertFalse("apps ring is not the context fraction", hasTag("composer_context_ring", unmerged = true))
        assertStateDescription("composer_functions_button", "Task progress: 0 of 2 completed")
        assertProgress("composer_task_progress", ProgressBarRangeInfo(0f, 0f..1f))

        runBlocking { app.container.stores!!.todos.update(first.id, done = true) }
        CollabTestSupport.waitFor("half plan done") {
            viewModel.uiState.value.todo.count { it.done } == 1
        }
        composeRule.waitForIdle()
        assertStateDescription("composer_functions_button", "Task progress: 1 of 2 completed")
        assertProgress("composer_task_progress", ProgressBarRangeInfo(0.5f, 0f..1f))

        runBlocking { app.container.stores!!.todos.update(second.id, done = true) }
        CollabTestSupport.waitFor("plan complete") {
            viewModel.uiState.value.todo.all { it.done }
        }
        composeRule.waitForIdle()
        assertStateDescription("composer_functions_button", "All 2 tasks completed")
        assertProgress("composer_task_progress", ProgressBarRangeInfo(1f, 0f..1f))
    }

    @Test
    fun appsRingIsIndeterminateForActiveWorkWithoutPlan() {
        val node = FakeUiNodeGateway().apply {
            workers = listOf(
                WorkerSummary(
                    id = "w-running",
                    name = "Runner",
                    status = "running",
                    createdAt = 1,
                    updatedAt = 1,
                ),
            )
        }
        assertTrue(runBlocking { app.container.resetForTests(node, FakeUiKimiGateway()) })
        runBlocking { app.container.stores!!.cache.savePaired(CollabTestSupport.pairedNode()) }
        val viewModel = launchChat()
        CollabTestSupport.waitFor("running worker synced") {
            viewModel.uiState.value.workers.any { it.status == "running" }
        }
        CollabTestSupport.waitFor("plan empty") { viewModel.uiState.value.todo.isEmpty() }
        composeRule.waitForIdle()

        assertTrue(hasTag("composer_task_progress", unmerged = true))
        assertFalse(hasTag("composer_context_ring", unmerged = true))
        assertStateDescription("composer_functions_button", "Tasks in progress")
        assertProgress("composer_task_progress", ProgressBarRangeInfo.Indeterminate)

        // Short-press Apps/function panel behavior is unchanged by the ring.
        composeRule.onNodeWithTag("composer_functions_button").performClick()
        waitForTag("function_sheet")
        composeRule.onNodeWithTag("function_item_tasks").assertIsDisplayed()
        composeRule.onNodeWithTag("function_item_settings").assertIsDisplayed()
    }
}
