package app.collab

import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createEmptyComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTextInput
import androidx.lifecycle.ViewModelProvider
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import app.collab.model.ModelCompletion
import app.collab.model.ModelToolCall
import app.collab.model.WorkerSummary
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class TaskCancelUiTest {
    @get:Rule
    val composeRule = createEmptyComposeRule()

    private lateinit var app: CollabApplication
    private var scenario: ActivityScenario<MainActivity>? = null

    private val worker = WorkerSummary(
        id = "w1",
        title = "Builder",
        projectId = "proj",
        profileId = "p1",
        profileRevision = 1,
        name = "Builder",
        modelAlias = "kimi",
        modelName = "Kimi K2",
        effort = "high",
        status = "running",
        currentActivity = "Editing files",
        turn = 1,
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
        runCatching { scenario?.close() }
        scenario = null
        runBlocking { app.container.closeForTests() }
    }

    @Test
    fun taskCancelDialogRequiresExplicitConfirmAndDeclineHasNoAbortSideEffect() {
        val gateway = FakeUiNodeGateway().apply { workers = listOf(worker) }
        val kimi = FakeUiKimiGateway().apply {
            enqueue(taskCancelCompletion("call_1"))
            enqueue(textCompletion("Declined safely"))
            enqueue(taskCancelCompletion("call_2"))
            enqueue(textCompletion("Cancelled safely"))
        }
        assertTrue(runBlocking { app.container.resetForTests(gateway, kimi) })
        runBlocking {
            val stores = app.container.stores!!
            stores.cache.savePaired(CollabTestSupport.pairedNode())
            stores.settings.saveApiKey("test-key")
        }

        val launched = ActivityScenario.launch(MainActivity::class.java)
        scenario = launched
        val ref = java.util.concurrent.atomic.AtomicReference<CollabViewModel>()
        launched.onActivity { activity ->
            ref.set(ViewModelProvider(activity)[CollabViewModel::class.java])
        }
        val viewModel = requireNotNull(ref.get())
        CollabTestSupport.waitFor("ui loaded") { !viewModel.uiState.value.loading }
        CollabTestSupport.waitFor("worker loaded") { viewModel.uiState.value.workers.any { it.id == "w1" } }
        composeRule.waitForIdle()

        // First prompt: decline; the dialog shows Worker name/brief and never aborts.
        composeRule.onNodeWithTag("composer_input").performTextInput("Please cancel the worker")
        composeRule.waitForIdle()
        composeRule.onNodeWithTag("composer_action_button").performClick()
        waitForTag("task_cancel_dialog")
        composeRule.onNodeWithText("Worker: Builder").assertIsDisplayed()
        assertTrue(
            "removed worker brief must not be shown",
            composeRule.onAllNodesWithText("Fix bug").fetchSemanticsNodes().isEmpty(),
        )
        assertTrue("no abort before explicit confirm", gateway.abortAttempts.isEmpty())
        composeRule.onNodeWithTag("task_cancel_decline").performClick()
        waitForTagGone("task_cancel_dialog")
        CollabTestSupport.waitFor("assistant replied after decline") {
            viewModel.uiState.value.timeline.any { it.content == "Declined safely" }
        }
        CollabTestSupport.waitFor("director idle after decline") {
            !viewModel.uiState.value.directorActive && viewModel.uiState.value.pendingTaskCancel == null
        }
        assertTrue("decline must not call abort", gateway.abortAttempts.isEmpty())

        // Second prompt: explicit confirm invokes abort once.
        composeRule.onNodeWithTag("composer_input").performTextInput("Now cancel the worker")
        composeRule.waitForIdle()
        composeRule.onNodeWithTag("composer_action_button").performClick()
        waitForTag("task_cancel_dialog")
        composeRule.onNodeWithText("Worker: Builder").assertIsDisplayed()
        composeRule.onNodeWithTag("task_cancel_confirm").performClick()
        CollabTestSupport.waitFor("abort called after confirm") { gateway.abortAttempts.size == 1 }
        assertEquals("w1", gateway.abortAttempts.single().first)
        assertTrue(gateway.abortAttempts.single().second.isNotBlank())
        waitForTagGone("task_cancel_dialog")
        CollabTestSupport.waitFor("assistant replied after confirm") {
            viewModel.uiState.value.timeline.any { it.content == "Cancelled safely" }
        }
    }

    private fun taskCancelCompletion(callId: String) = ModelCompletion(
        content = null,
        reasoning = "Need user confirmation",
        toolCalls = listOf(
            ModelToolCall(
                id = callId,
                name = "task_cancel",
                arguments = """{"workerId":"w1","confirm":true}""",
            ),
        ),
        usage = null,
        finishReason = "tool_calls",
    )

    private fun textCompletion(text: String) = ModelCompletion(
        content = text,
        reasoning = null,
        toolCalls = emptyList(),
        usage = null,
        finishReason = "stop",
    )

    private fun waitForTag(tag: String) {
        composeRule.waitUntil(10_000) {
            composeRule.onAllNodesWithTag(tag).fetchSemanticsNodes().isNotEmpty()
        }
        composeRule.waitForIdle()
    }

    private fun waitForTagGone(tag: String) {
        composeRule.waitUntil(10_000) {
            composeRule.onAllNodesWithTag(tag).fetchSemanticsNodes().isEmpty()
        }
        composeRule.waitForIdle()
    }
}
