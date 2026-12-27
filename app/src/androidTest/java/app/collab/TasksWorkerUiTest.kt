package app.collab

import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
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
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.test.performTextInput
import androidx.lifecycle.ViewModelProvider
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import app.collab.model.ChildProfile
import app.collab.model.ModelInfo
import app.collab.model.ProjectInfo
import app.collab.model.WorkerSnapshot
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

    private val model = ModelInfo(
        alias = "kimi",
        name = "Kimi K2",
        provider = "kimi",
        modelId = "k2",
        efforts = listOf("low", "high", "max"),
        defaultEffort = "high",
    )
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
    private val project = ProjectInfo(id = "proj", name = "Collab App")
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
        error = "",
        changedPaths = listOf("app/Main.kt"),
        testEvidence = listOf("unit"),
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
    fun tasksShowTodoAndWorkersWithSeparateSteerAndAbortAndProfileEditing() {
        val gateway = FakeUiNodeGateway().apply {
            projects = listOf(project)
            models = listOf(model)
            profiles = listOf(profile)
            workers = listOf(worker)
        }
        assertTrue(runBlocking { app.container.resetForTests(gateway, FakeUiKimiGateway()) })
        runBlocking {
            val stores = app.container.stores!!
            stores.cache.replaceModels(listOf(model))
            stores.cache.replaceProfiles(listOf(profile))
            stores.cache.replaceProjects(listOf(project))
            stores.cache.replaceWorkers(listOf(worker))
            stores.todos.add("Ship release")
            stores.cache.savePaired(CollabTestSupport.pairedNode())
        }

        val launched = ActivityScenario.launch(MainActivity::class.java)
        scenario = launched
        waitForLoaded(launched)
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
            "Craft-style task cards stay compact and move model/project/result to detail",
            composeRule.onAllNodesWithText("Model: Kimi K2 · high").fetchSemanticsNodes().isEmpty() &&
                composeRule.onAllNodesWithText("Project: Collab App").fetchSemanticsNodes().isEmpty() &&
                composeRule.onAllNodesWithText("Result: Partial result").fetchSemanticsNodes().isEmpty(),
        )
        assertTrue(
            "manual todo input must be removed",
            composeRule.onAllNodesWithTag("todo_add_input").fetchSemanticsNodes().isEmpty(),
        )
        assertTrue(
            "manual todo button must be removed",
            composeRule.onAllNodesWithTag("todo_add_button").fetchSemanticsNodes().isEmpty(),
        )
        // Cards are compact: one status header, one-line result, no profile/activity duplicate, no steer composer.
        assertTrue(
            "duplicate status line must be removed from cards",
            composeRule.onAllNodesWithText("State: Running").fetchSemanticsNodes().isEmpty(),
        )
        assertTrue(
            "card shows exactly one activity/result summary line",
            composeRule.onAllNodesWithText("Activity: Editing files").fetchSemanticsNodes().isEmpty(),
        )
        assertTrue(
            composeRule.onAllNodesWithTag("worker_card_steer_input_w1").fetchSemanticsNodes().isEmpty(),
        )
        assertTrue(
            composeRule.onAllNodesWithTag("worker_card_steer_send_w1").fetchSemanticsNodes().isEmpty(),
        )
        assertTrue(composeRule.onAllNodesWithText("Builder").fetchSemanticsNodes().isNotEmpty())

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
            .performScrollToNode(hasTestTag("worker_detail_result"))
        composeRule.onNodeWithTag("worker_detail_result").assertIsDisplayed()
            .assertTextContains("Partial result")
        composeRule.onNodeWithTag("worker_detail_list")
            .performScrollToNode(hasTestTag("worker_detail_changed_paths"))
        composeRule.onNodeWithTag("worker_detail_changed_paths").assertExists()
        composeRule.onNodeWithTag("worker_detail_list")
            .performScrollToNode(hasTestTag("worker_detail_test_evidence"))
        composeRule.onNodeWithTag("worker_detail_test_evidence").assertExists()
        assertTrue(gateway.steerCalls.isEmpty())
        assertTrue(gateway.abortCalls.isEmpty())

        // Abort is a separate overflow action, not conflated with steering.
        composeRule.onNodeWithTag("worker_overflow").performClick()
        waitForTag("worker_abort_action")
        composeRule.onNodeWithTag("worker_abort_action").performClick()
        waitForTag("worker_abort_confirm")
        composeRule.onNodeWithTag("worker_abort_confirm").performClick()
        CollabTestSupport.waitFor("worker abort request") { gateway.abortCalls.size == 1 }
        assertEquals("w1", gateway.abortCalls.single().first)
        assertTrue("abort requestId", gateway.abortCalls.single().second.isNotBlank())
        assertTrue("abort must not send steer", gateway.steerCalls.isEmpty())

        assertTrue(
            "steer composer exists only in WorkerDetail",
            composeRule.onAllNodesWithTag("worker_card_steer_input_w1").fetchSemanticsNodes().isEmpty(),
        )
        composeRule.onNodeWithTag("worker_detail_steer_input").performTextInput("Please add tests")
        composeRule.waitForIdle()
        composeRule.onNodeWithTag("worker_detail_steer_send").performClick()
        CollabTestSupport.waitFor("worker steer request") { gateway.steerCalls.size == 1 }
        assertEquals("w1", gateway.steerCalls.single().first)
        assertEquals("Please add tests", gateway.steerCalls.single().third)
        assertTrue("steer requestId", gateway.steerCalls.single().second.isNotBlank())
        assertEquals("abort remains single call", 1, gateway.abortCalls.size)

        composeRule.onNodeWithTag("top_bar_back").performClick()
        waitForTag("tasks_screen")
        assertTrue(
            "Child agents entry must be removed from Tasks",
            composeRule.onAllNodesWithTag("tasks_profiles_link").fetchSemanticsNodes().isEmpty(),
        )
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
        waitForText("Synced from Test Node")

        waitForTag("profile_row_p1")
        assertTrue(
            "Child agents must not show chat provider sign-in state",
            composeRule.onAllNodesWithText("Signed in", substring = true)
                .fetchSemanticsNodes().isEmpty(),
        )
        composeRule.onNodeWithTag("profile_row_p1").assertExists()
        composeRule.onNodeWithText("Kimi K2 · low", substring = true).assertExists()
        composeRule.onNodeWithTag("profile_row_p1").performClick()
        waitForTag("child_profile_edit_screen")
        composeRule.waitUntil(10_000) {
            inputText("profile_name_input") == "Builder"
        }
        composeRule.onNodeWithTag("profile_effort_field").assertTextContains("low", substring = true)
        composeRule.onNodeWithTag("profile_effort_field").performClick()
        waitForTag("profile_effort_field:option:high")
        composeRule.onNodeWithTag("profile_effort_field:option:high").performClick()
        composeRule.waitForIdle()
        composeRule.onNodeWithTag("profile_save_button").performScrollTo()
        composeRule.waitForIdle()
        composeRule.onNodeWithTag("profile_save_button")
            .performSemanticsAction(SemanticsActions.OnClick)
        CollabTestSupport.waitFor("profile update") { gateway.profileWrites.size == 1 }
        val written = gateway.profileWrites.single()
        assertEquals("Builder", written.name)
        assertEquals("kimi", written.modelAlias)
        assertEquals("high", written.effort)
        assertEquals(2, written.revision)

        waitForTag("settings_child_agents_screen")
        CollabTestSupport.waitFor("updated profile row") {
            composeRule.onAllNodesWithText("Kimi K2 · high", substring = true)
                .fetchSemanticsNodes().isNotEmpty()
        }
    }

    private fun waitForLoaded(scenario: ActivityScenario<MainActivity>) {
        val ref = java.util.concurrent.atomic.AtomicReference<CollabViewModel>()
        scenario.onActivity { activity ->
            ref.set(ViewModelProvider(activity)[CollabViewModel::class.java])
        }
        val viewModel = requireNotNull(ref.get())
        CollabTestSupport.waitFor("ui loaded") { !viewModel.uiState.value.loading }
        composeRule.waitForIdle()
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

    private fun inputText(tag: String): String {
        val nodes = composeRule.onAllNodesWithTag(tag).fetchSemanticsNodes()
        val node = nodes.firstOrNull() ?: return ""
        return node.config.getOrNull(SemanticsProperties.EditableText)?.text
            ?: node.config.getOrNull(SemanticsProperties.Text)?.joinToString("") { it.text }
            ?: ""
    }
}
