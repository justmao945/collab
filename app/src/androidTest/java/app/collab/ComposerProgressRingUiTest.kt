package app.collab

import androidx.compose.ui.semantics.ProgressBarRangeInfo
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createEmptyComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTextInput
import androidx.lifecycle.ViewModelProvider
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import app.collab.model.AgentSettings
import app.collab.model.ModelCompletion
import app.collab.model.ModelDelta
import app.collab.model.ToolSpec
import app.collab.model.WorkerSummary
import app.collab.net.DirectorGateway
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonArray
import org.junit.After
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class ComposerProgressRingUiTest {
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
        runCatching { app.container.clock = System::currentTimeMillis }
        runBlocking { app.container.closeForTests() }
    }

    private fun hasTag(tag: String, unmerged: Boolean = false): Boolean =
        composeRule.onAllNodesWithTag(tag, useUnmergedTree = unmerged).fetchSemanticsNodes().isNotEmpty()

    private fun waitForTag(tag: String) {
        composeRule.waitUntil(10_000) { hasTag(tag) }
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

    private fun worker(id: String, status: String) = WorkerSummary(
        id = id,
        name = id,
        title = id,
        status = status,
        createdAt = 1,
        updatedAt = 1,
    )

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
    fun appsRingShowsWorkerBatchProgressAndCompleteState() {
        val node = FakeUiNodeGateway().apply {
            workers = listOf(worker("w-1", "running"), worker("w-2", "running"))
        }
        assertTrue(runBlocking { app.container.resetForTests(node, FakeUiKimiGateway()) })
        runBlocking { app.container.stores!!.cache.savePaired(CollabTestSupport.pairedNode()) }
        val viewModel = launchChat()
        CollabTestSupport.waitFor("two running workers synced") {
            viewModel.uiState.value.workers.count { it.status == "running" } == 2
        }
        composeRule.waitForIdle()

        assertTrue(hasTag("composer_task_progress", unmerged = true))
        assertFalse("apps ring is not the context fraction", hasTag("composer_context_ring", unmerged = true))
        assertStateDescription(
            "composer_functions_button",
            "Subtask progress: 0 of 2 finished, in progress",
        )
        assertProgress("composer_task_progress", ProgressBarRangeInfo(0f, 0f..1f))

        node.workers = node.workers.map { if (it.id == "w-1") it.copy(status = "idle") else it }
        CollabTestSupport.waitFor("one worker finished") {
            viewModel.uiState.value.workers.any { it.id == "w-1" && it.status == "idle" }
        }
        composeRule.waitForIdle()
        assertStateDescription(
            "composer_functions_button",
            "Subtask progress: 1 of 2 finished, in progress",
        )
        assertProgress("composer_task_progress", ProgressBarRangeInfo(0.5f, 0f..1f))

        node.workers = node.workers.map { it.copy(status = "idle") }
        CollabTestSupport.waitFor("worker batch finished") {
            val workers = viewModel.uiState.value.workers
            workers.count { it.id == "w-1" || it.id == "w-2" } == 2 &&
                workers.all { it.status == "idle" }
        }
        composeRule.waitForIdle()
        assertStateDescription("composer_functions_button", "All 2 subtasks finished")
        assertProgress("composer_task_progress", ProgressBarRangeInfo(1f, 0f..1f))
    }

    @Test
    fun appsRingHiddenWhileDirectorActiveWithoutSubtasks() {
        val gateway = HoldingKimiGateway()
        val node = FakeUiNodeGateway()
        assertTrue(runBlocking { app.container.resetForTests(node, gateway) })
        runBlocking {
            app.container.stores!!.settings.saveApiKey("test-director-key")
            app.container.stores!!.settings.saveAgentSettings(AgentSettings())
        }
        val viewModel = launchChat()
        CollabTestSupport.waitFor("chat loaded") { !viewModel.uiState.value.loading }
        composeRule.onNodeWithTag("composer_input").performTextInput("Hello without subtasks")
        composeRule.waitForIdle()
        composeRule.onNodeWithTag("composer_action_button").performClick()
        CollabTestSupport.waitFor("director active") {
            viewModel.uiState.value.directorActive && gateway.started.isCompleted
        }
        composeRule.waitForIdle()

        assertFalse(
            "director activity alone shows no subtask ring",
            hasTag("composer_task_progress", unmerged = true),
        )
        assertStateDescription("composer_functions_button", "No active subtasks")

        gateway.release.complete(Unit)
        CollabTestSupport.waitFor("director idle") { !viewModel.uiState.value.directorActive }
    }

    @Test
    fun appsRingShowsSubtaskProgressAndOpensFunctions() {
        val node = FakeUiNodeGateway().apply {
            workers = listOf(worker("w-running", "running"))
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
        assertStateDescription(
            "composer_functions_button",
            "Subtask progress: 0 of 1 finished, in progress",
        )
        assertProgress("composer_task_progress", ProgressBarRangeInfo(0f, 0f..1f))

        // Short-press Apps/function panel behavior is unchanged by the ring.
        composeRule.onNodeWithTag("composer_functions_button").performClick()
        waitForTag("function_sheet")
        composeRule.onNodeWithTag("function_item_tasks").assertIsDisplayed()
        composeRule.onNodeWithTag("function_item_settings").assertIsDisplayed()
    }

    private class HoldingKimiGateway : DirectorGateway {
        val started = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()

        override suspend fun streamChat(
            providerId: String,
            modelId: String,
            apiKey: String,
            sessionId: String,
            messages: JsonArray,
            tools: List<ToolSpec>,
            reasoningEffort: String,
            onDelta: (ModelDelta) -> Unit,
        ): ModelCompletion {
            started.complete(Unit)
            release.await()
            return ModelCompletion("Done", null, emptyList(), null, "stop")
        }

        override suspend fun webSearch(
            providerId: String,
            apiKey: String,
            query: String,
            count: Int,
            needContent: Boolean,
        ): String = """{"search_results":[]}"""

        override suspend fun fetch(providerId: String, apiKey: String, url: String): String =
            """{"content":""}"""

        override suspend fun testApiKey(providerId: String, apiKey: String, sessionId: String) = Unit
    }
}
