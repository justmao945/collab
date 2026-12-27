package app.collab

import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertTextContains
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.junit4.createEmptyComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performScrollToNode
import androidx.compose.ui.test.performTextInput
import androidx.lifecycle.ViewModelProvider
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import app.collab.model.NodeAgent
import app.collab.model.NodeAgentDetail
import app.collab.model.NodeAgentTool
import app.collab.model.ProjectInfo
import app.collab.model.WorkerCounts
import app.collab.model.WorkerSummary
import app.collab.model.WorkerUsage
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class TasksWorkerUiTest {
    @get:Rule
    val composeRule = createEmptyComposeRule()

    private lateinit var app: CollabApplication
    private var scenario: ActivityScenario<MainActivity>? = null

    private val agent = NodeAgent(
        id = "p1",
        name = "Builder",
        description = "Implementation",
        provider = "kimi",
        modelAlias = "kimi",
        modelName = "Kimi K2",
        modelId = "k2",
        effort = "low",
        revision = 2,
    )
    private val agentDetail = NodeAgentDetail(
        id = "p1",
        name = "Builder",
        description = "Implementation",
        provider = "kimi",
        modelAlias = "kimi",
        modelName = "Kimi K2",
        modelId = "k2",
        effort = "low",
        revision = 2,
        contextWindow = 1_000_000,
        prompt = "Read-only child prompt",
        tools = listOf(NodeAgentTool("read", "Read files")),
    )
    private val project = ProjectInfo(id = "proj", name = "Collab App", root = "/work", activeWorkers = 1)
    private val worker = WorkerSummary(
        id = "w1",
        name = "Builder",
        projectId = "proj",
        projectName = "Collab App",
        profileId = "p1",
        profileName = "Builder",
        profileRevision = 2,
        modelAlias = "kimi",
        modelName = "Kimi K2",
        effort = "high",
        status = "running",
        currentActivity = "Editing files",
        turn = 3,
        createdAt = 1000,
        updatedAt = 2000,
        elapsedMs = 3000,
        usage = WorkerUsage(
            contextTokens = 1200,
            contextWindow = 100000,
            inputTokens = 900,
            outputTokens = 120,
            cachedInputTokens = 300,
            requests = 2,
            outputTokensPerSecond = 15.5,
        ),
        counts = WorkerCounts(changedFiles = 1, testEvidence = 1),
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
    fun tasksShowSummaryWorkersAndReadOnlyBuiltInAgents() {
        val gateway = FakeUiNodeGateway().apply {
            projects = listOf(project)
            agents = listOf(agent)
            agentDetails = mapOf("p1" to agentDetail)
            workers = listOf(worker)
        }
        assertTrue(runBlocking { app.container.resetForTests(gateway, FakeUiKimiGateway()) })
        runBlocking {
            val stores = app.container.stores!!
            stores.todos.add("Ship release")
            stores.cache.savePaired(CollabTestSupport.pairedNode())
        }

        val launched = ActivityScenario.launch(MainActivity::class.java)
        scenario = launched
        val viewModel = waitForLoaded(launched)
        CollabTestSupport.waitFor("worker summary loaded") {
            viewModel.uiState.value.workers.any { it.id == "w1" }
        }
        composeRule.onNodeWithTag("composer_functions_button").performClick()
        waitForTag("function_sheet")
        composeRule.onNodeWithTag("function_item_tasks").performClick()
        waitForTag("tasks_screen")

        waitForTag("tasks_summary")
        waitForText("Chat plan")
        waitForText("Ship release")
        waitForText("Active")
        waitForTag("worker_card_w1")
        waitForText("Builder")
        composeRule.waitForIdle()
        composeRule.onNodeWithText("Chat plan").assertIsDisplayed()
        composeRule.onNodeWithText("Ship release").assertIsDisplayed()
        composeRule.onNodeWithText("Active").assertIsDisplayed()
        composeRule.onNodeWithText("Builder").assertIsDisplayed()
        assertTrue(
            "compact task cards move model/project/output to read-only detail",
            composeRule.onAllNodesWithText("Model: Kimi K2 · high").fetchSemanticsNodes().isEmpty() &&
                composeRule.onAllNodesWithText("Project: Collab App").fetchSemanticsNodes().isEmpty() &&
                composeRule.onAllNodesWithText("Partial result").fetchSemanticsNodes().isEmpty(),
        )
        assertTrue(composeRule.onAllNodesWithTag("todo_add_input").fetchSemanticsNodes().isEmpty())
        assertTrue(composeRule.onAllNodesWithTag("todo_add_button").fetchSemanticsNodes().isEmpty())
        assertTrue(composeRule.onAllNodesWithTag("worker_card_steer_input_w1").fetchSemanticsNodes().isEmpty())
        assertTrue(composeRule.onAllNodesWithTag("worker_card_steer_send_w1").fetchSemanticsNodes().isEmpty())

        composeRule.onNodeWithTag("worker_card_open_w1").performClick()
        waitForTag("worker_detail_screen")
        composeRule.onNodeWithTag("worker_overflow").assertIsDisplayed()
        composeRule.onNodeWithTag("worker_detail_status").assertExists()
        composeRule.onNodeWithTag("worker_detail_list")
            .performScrollToNode(hasTestTag("worker_detail_model"))
        composeRule.onNodeWithTag("worker_detail_model").assertIsDisplayed()
            .assertTextContains("Kimi K2 · high")
        composeRule.onNodeWithTag("worker_detail_activity").assertIsDisplayed()
            .assertTextContains("Editing files")
        composeRule.onNodeWithTag("worker_detail_list")
            .performScrollToNode(hasTestTag("worker_detail_project"))
        composeRule.onNodeWithTag("worker_detail_project").assertIsDisplayed()
            .assertTextContains("Collab App")
        composeRule.onNodeWithTag("worker_detail_list")
            .performScrollToNode(hasTestTag("worker_detail_changed_count"))
        composeRule.onNodeWithTag("worker_detail_changed_count").assertIsDisplayed()
            .assertTextContains("1")
        composeRule.onNodeWithTag("worker_detail_list")
            .performScrollToNode(hasTestTag("worker_detail_tests_count"))
        composeRule.onNodeWithTag("worker_detail_tests_count").assertIsDisplayed()
            .assertTextContains("1")
        assertTrue(
            "output panels are removed from WorkerDetail",
            composeRule.onAllNodesWithTag("worker_detail_result").fetchSemanticsNodes().isEmpty() &&
                composeRule.onAllNodesWithTag("worker_detail_changed_paths").fetchSemanticsNodes().isEmpty() &&
                composeRule.onAllNodesWithTag("worker_detail_test_evidence").fetchSemanticsNodes().isEmpty(),
        )
        assertTrue(gateway.steerCalls.isEmpty())
        assertTrue(gateway.abortCalls.isEmpty())

        // Active workers can be steered while running.
        composeRule.onNodeWithTag("worker_detail_steer_input").performTextInput("Please add tests")
        composeRule.waitForIdle()
        composeRule.onNodeWithTag("worker_detail_steer_send").performClick()
        CollabTestSupport.waitFor("worker steer request") { gateway.steerCalls.size == 1 }
        assertEquals("w1", gateway.steerCalls.single().first)
        assertEquals("Please add tests", gateway.steerCalls.single().third)
        assertTrue("steer requestId", gateway.steerCalls.single().second.isNotBlank())
        assertTrue("steer must not abort", gateway.abortCalls.isEmpty())

        // Abort is a separate overflow action; once terminal, controls disappear.
        composeRule.onNodeWithTag("worker_overflow").performClick()
        waitForTag("worker_abort_action")
        composeRule.onNodeWithTag("worker_abort_action").performClick()
        waitForTag("worker_abort_confirm")
        composeRule.onNodeWithTag("worker_abort_confirm").performClick()
        CollabTestSupport.waitFor("worker abort request") { gateway.abortCalls.size == 1 }
        assertEquals("w1", gateway.abortCalls.single().first)
        assertTrue("abort requestId", gateway.abortCalls.single().second.isNotBlank())
        CollabTestSupport.waitFor("terminal worker hides controls") {
            viewModel.uiState.value.worker("w1")?.status == "cancelled"
        }
        composeRule.waitForIdle()
        assertTrue(
            "terminal workers hide abort and steer controls",
            composeRule.onAllNodesWithTag("worker_overflow").fetchSemanticsNodes().isEmpty() &&
                composeRule.onAllNodesWithTag("worker_detail_steer_input").fetchSemanticsNodes().isEmpty(),
        )

        composeRule.onNodeWithTag("top_bar_back").performClick()
        waitForTag("tasks_screen")
        assertTrue(composeRule.onAllNodesWithTag("tasks_profiles_link").fetchSemanticsNodes().isEmpty())
        composeRule.onNodeWithTag("top_bar_back").performClick()
        waitForTag("chat_screen")
        composeRule.onNodeWithTag("composer_functions_button").performClick()
        waitForTag("function_sheet")
        composeRule.onNodeWithTag("function_item_settings").performClick()
        waitForTag("settings_screen")
        composeRule.onNodeWithTag("settings_agent").performClick()
        waitForTag("settings_agents_screen")
        composeRule.onNodeWithTag("agent_row_children").performClick()
        waitForTag("settings_child_agents_screen")
        waitForTag("child_agent_row_p1")
        assertTrue(
            "child agents must not show chat provider sign-in state",
            composeRule.onAllNodesWithText("Signed in", substring = true)
                .fetchSemanticsNodes().isEmpty(),
        )
        composeRule.onNodeWithTag("child_agent_row_p1").assertExists()
        composeRule.onAllNodesWithText("Kimi K2", substring = true).fetchSemanticsNodes().isNotEmpty()
        composeRule.onNodeWithTag("child_agent_row_p1").performClick()
        waitForTag("settings_child_agent_detail_screen")
        waitForTag("child_agent_detail_summary")
        assertTrue(
            "read-only built-in agent detail never opens an editor",
            composeRule.onAllNodesWithTag("child_profile_edit_screen").fetchSemanticsNodes().isEmpty() &&
                composeRule.onAllNodesWithTag("profile_save_button").fetchSemanticsNodes().isEmpty() &&
                composeRule.onAllNodesWithTag("agent_autosave").fetchSemanticsNodes().isEmpty(),
        )
        composeRule.onNodeWithTag("top_bar_back").performClick()
        waitForTag("settings_child_agents_screen")
    }

    private fun waitForLoaded(scenario: ActivityScenario<MainActivity>): CollabViewModel {
        val ref = java.util.concurrent.atomic.AtomicReference<CollabViewModel>()
        scenario.onActivity { activity ->
            ref.set(ViewModelProvider(activity)[CollabViewModel::class.java])
        }
        val viewModel = requireNotNull(ref.get())
        CollabTestSupport.waitFor("ui loaded") { !viewModel.uiState.value.loading }
        composeRule.waitForIdle()
        return viewModel
    }

    private fun waitForText(text: String) {
        composeRule.waitUntil(10_000) {
            composeRule.onAllNodesWithText(text, useUnmergedTree = true)
                .fetchSemanticsNodes().isNotEmpty()
        }
        composeRule.waitForIdle()
    }

    private fun waitForTag(tag: String) {
        composeRule.waitUntil(10_000) {
            composeRule.onAllNodesWithTag(tag).fetchSemanticsNodes().isNotEmpty()
        }
        composeRule.waitForIdle()
    }
}
