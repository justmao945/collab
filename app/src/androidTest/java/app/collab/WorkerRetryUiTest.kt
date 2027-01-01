package app.collab

import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createEmptyComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.test.performTextInput
import androidx.lifecycle.ViewModelProvider
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import app.collab.model.WorkerSummary
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class WorkerRetryUiTest {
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
    fun steerAndAbortRetriesReuseRequestIdsAndEditingStartsNewIntent() {
        val gateway = FakeUiNodeGateway().apply {
            workers = listOf(worker)
        }
        assertTrue(runBlocking { app.container.resetForTests(gateway, FakeUiKimiGateway()) })
        runBlocking {
            app.container.stores!!.cache.savePaired(CollabTestSupport.pairedNode())
        }
        val launched = ActivityScenario.launch(MainActivity::class.java)
        scenario = launched
        val viewModelRef = java.util.concurrent.atomic.AtomicReference<CollabViewModel>()
        launched.onActivity { activity ->
            viewModelRef.set(ViewModelProvider(activity)[CollabViewModel::class.java])
        }
        val viewModel = requireNotNull(viewModelRef.get())
        CollabTestSupport.waitFor("ui loaded") { !viewModel.uiState.value.loading }
        CollabTestSupport.waitFor("worker loaded") { viewModel.uiState.value.workers.any { it.id == "w1" } }
        launched.onActivity { activity ->
            ViewModelProvider(activity)[CollabViewModel::class.java].navigate(AppRoute.WorkerDetail("w1"))
        }
        waitForTag("worker_detail_screen")
        waitForTag("worker_detail_steer_input")
        composeRule.onNodeWithTag("worker_detail_steer_input").assertIsDisplayed()

        // Manual retry after a transport failure must reuse the stable requestId and payload.
        gateway.steerFailuresRemaining = 1
        composeRule.onNodeWithTag("worker_detail_steer_input").performTextInput("Please retry")
        composeRule.onNodeWithTag("worker_detail_steer_send")
            .performSemanticsAction(SemanticsActions.OnClick)
        CollabTestSupport.waitFor("first steer attempt") { gateway.steerAttempts.size == 1 }
        CollabTestSupport.waitFor("first failure reflected in UI") {
            viewModel.uiState.value.message != null
        }
        composeRule.waitForIdle()
        composeRule.onNodeWithTag("worker_detail_steer_send")
            .performSemanticsAction(SemanticsActions.OnClick)
        CollabTestSupport.waitFor("steer retry attempt") { gateway.steerAttempts.size == 2 }
        assertEquals("Please retry", gateway.steerAttempts[0].third)
        assertEquals(gateway.steerAttempts[0].second, gateway.steerAttempts[1].second)
        assertEquals(gateway.steerAttempts[0].third, gateway.steerAttempts[1].third)
        CollabTestSupport.waitFor("steer success clears draft") {
            gateway.steerCalls.size == 1 && steerInputText().isEmpty()
        }
        composeRule.waitForIdle()

        // Editing starts a new intent: same new text retried would reuse a new id, and the first
        // failed intent id is never reused after the draft changes.
        composeRule.onNodeWithTag("worker_detail_steer_input").performTextInput("Please retry more")
        composeRule.waitForIdle()
        composeRule.onNodeWithTag("worker_detail_steer_send")
            .performSemanticsAction(SemanticsActions.OnClick)
        CollabTestSupport.waitFor("edited steer request") { gateway.steerAttempts.size == 3 }
        assertNotEquals(gateway.steerAttempts[1].second, gateway.steerAttempts[2].second)
        assertEquals("Please retry more", gateway.steerAttempts[2].third)

        // Abort manual retry after transport failure also reuses the same stable requestId.
        gateway.abortFailuresRemaining = 1
        composeRule.onNodeWithTag("worker_overflow").performSemanticsAction(SemanticsActions.OnClick)
        waitForTag("worker_abort_action")
        composeRule.onNodeWithTag("worker_abort_action").performSemanticsAction(SemanticsActions.OnClick)
        waitForTag("worker_abort_confirm")
        composeRule.onNodeWithTag("worker_abort_confirm").performSemanticsAction(SemanticsActions.OnClick)
        CollabTestSupport.waitFor("first abort attempt") { gateway.abortAttempts.size == 1 }
        waitForTagGone("worker_abort_confirm")
        composeRule.waitForIdle()
        composeRule.onNodeWithTag("worker_overflow").performSemanticsAction(SemanticsActions.OnClick)
        waitForTag("worker_abort_action")
        composeRule.onNodeWithTag("worker_abort_action").performSemanticsAction(SemanticsActions.OnClick)
        waitForTag("worker_abort_confirm")
        composeRule.onNodeWithTag("worker_abort_confirm").performSemanticsAction(SemanticsActions.OnClick)
        CollabTestSupport.waitFor("abort retry attempt") { gateway.abortAttempts.size == 2 }
        assertEquals("w1", gateway.abortAttempts[0].first)
        assertEquals(gateway.abortAttempts[0].second, gateway.abortAttempts[1].second)
        assertTrue(gateway.abortAttempts[0].second.isNotBlank())
    }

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

    private fun steerInputText(): String {
        val nodes = composeRule.onAllNodesWithTag("worker_detail_steer_input").fetchSemanticsNodes()
        val node = nodes.firstOrNull() ?: return ""
        return node.config.getOrNull(androidx.compose.ui.semantics.SemanticsProperties.EditableText)?.text.orEmpty()
    }
}
