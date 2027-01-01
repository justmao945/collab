package app.collab

import android.content.Intent
import androidx.compose.ui.test.junit4.createEmptyComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.lifecycle.ViewModelProvider
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import app.collab.db.TimelineMessageEntity
import app.collab.model.WorkerSummary
import app.collab.session.BackgroundWork
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/** Verifies the bounded back stack routes every detail origin back to where it came from. */
@RunWith(AndroidJUnit4::class)
class ChatBackNavigationUiTest {
    @get:Rule
    val composeRule = createEmptyComposeRule()

    private lateinit var app: CollabApplication
    private lateinit var viewModel: CollabViewModel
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
        runCatching { runBlocking { app.container.closeForTests() } }
    }

    @Test
    fun chatTaskCardBackReturnsToChatAndWorkerChainUnwindsOneLevel() {
        seed()
        launch()
        waitForTag("timeline_task")
        composeRule.onNodeWithTag("timeline_task").performClick()
        waitForTag("worker_detail_screen")
        assertEquals("w1", currentWorkerId())
        pressBack()
        waitForTag("chat_screen")
        assertTrue("back from task detail lands on Chat", routeIs(AppRoute.Chat))
        RedesignScreens.capture("chat_after_detail_back")

        // Chat -> W1 -> W2 -> recreate -> back -> W1 -> back -> Chat.
        openWorker("w1")
        waitForTag("worker_detail_screen")
        openWorker("w2")
        CollabTestSupport.waitFor("second worker active") { currentWorkerId() == "w2" }
        scenario?.recreate()
        composeRule.waitForIdle()
        waitForTag("worker_detail_screen")
        assertEquals("w2", currentWorkerId())
        pressBack()
        CollabTestSupport.waitFor("back to first worker") { currentWorkerId() == "w1" }
        waitForTag("worker_detail_screen")
        pressBack()
        CollabTestSupport.waitFor("back to Chat") { routeIs(AppRoute.Chat) }
        waitForTag("chat_screen")
    }

    @Test
    fun tasksWorkerDetailBackReturnsToTasks() {
        seed()
        launch()
        runOnMain { viewModel.navigate(AppRoute.Tasks) }
        waitForTag("tasks_screen")
        waitForTag("worker_card_open_w1")
        composeRule.onNodeWithTag("worker_card_open_w1").performClick()
        waitForTag("worker_detail_screen")
        pressBack()
        CollabTestSupport.waitFor("back to Tasks") { routeIs(AppRoute.Tasks) }
        waitForTag("tasks_screen")
    }

    @Test
    fun deepLinkWorkerBackReturnsToChat() {
        assertTrue(runBlocking { app.container.resetForTests(FakeUiNodeGateway(), FakeUiKimiGateway()) })
        val intent = Intent(
            InstrumentationRegistry.getInstrumentation().targetContext,
            MainActivity::class.java,
        ).putExtra(BackgroundWork.EXTRA_WORKER_ID, "w1")
        val launched = ActivityScenario.launch<MainActivity>(intent)
        scenario = launched
        launched.onActivity { activity ->
            activity.window.clearFlags(android.view.WindowManager.LayoutParams.FLAG_SECURE)
            viewModel = ViewModelProvider(activity)[CollabViewModel::class.java]
        }
        CollabTestSupport.waitFor("ui loaded") { !viewModel.uiState.value.loading }
        CollabTestSupport.waitFor("deep link opened worker") { routeIs(AppRoute.WorkerDetail("w1")) }
        waitForTag("worker_detail_screen")
        pressBack()
        CollabTestSupport.waitFor("deep link back to Chat") { routeIs(AppRoute.Chat) }
        waitForTag("chat_screen")
    }

    private fun seed() {
        val gateway = FakeUiNodeGateway().apply {
            workers = listOf(
                WorkerSummary(id = "w1", name = "Builder", title = "Builder", status = "running", currentActivity = "Editing"),
                WorkerSummary(id = "w2", name = "Reviewer", title = "Reviewer", status = "running", currentActivity = "Reading"),
            )
        }
        assertTrue(runBlocking { app.container.resetForTests(gateway, FakeUiKimiGateway()) })
        runBlocking {
            app.container.stores!!.cache.savePaired(CollabTestSupport.pairedNode())
            app.container.stores!!.database.timelineDao().upsert(
                TimelineMessageEntity(
                    id = "task1",
                    role = "task",
                    kind = "task",
                    content = "",
                    createdAt = 5,
                    status = "running",
                    refId = "w1",
                    title = "Builder",
                ),
            )
        }
    }

    private fun launch() {
        val launched = ActivityScenario.launch(MainActivity::class.java)
        scenario = launched
        launched.onActivity { activity ->
            activity.window.clearFlags(android.view.WindowManager.LayoutParams.FLAG_SECURE)
            viewModel = ViewModelProvider(activity)[CollabViewModel::class.java]
        }
        CollabTestSupport.waitFor("ui loaded") { !viewModel.uiState.value.loading }
        CollabTestSupport.waitFor("worker synced") { viewModel.uiState.value.workers.isNotEmpty() }
        composeRule.waitForIdle()
    }

    private fun openWorker(workerId: String) {
        runOnMain { viewModel.navigate(AppRoute.WorkerDetail(workerId)) }
        CollabTestSupport.waitFor("worker $workerId open") { currentWorkerId() == workerId }
        composeRule.waitForIdle()
    }

    private fun pressBack() {
        scenario?.onActivity { activity -> activity.onBackPressedDispatcher.onBackPressed() }
        composeRule.waitForIdle()
    }

    private fun routeIs(route: AppRoute): Boolean = viewModel.uiState.value.route == route

    private fun currentWorkerId(): String? =
        (viewModel.uiState.value.route as? AppRoute.WorkerDetail)?.workerId

    private fun runOnMain(block: () -> Unit) {
        scenario?.onActivity { block() }
    }

    private fun waitForTag(tag: String) {
        composeRule.waitUntil(10_000) {
            composeRule.onAllNodesWithTag(tag).fetchSemanticsNodes().isNotEmpty()
        }
        composeRule.waitForIdle()
    }
}
