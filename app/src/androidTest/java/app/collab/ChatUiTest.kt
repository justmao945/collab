package app.collab

import android.view.WindowManager
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createEmptyComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTextInput
import androidx.lifecycle.ViewModelProvider
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import app.collab.db.TimelineMessageEntity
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
class ChatUiTest {
    @get:Rule
    val composeRule = createEmptyComposeRule()

    private lateinit var app: CollabApplication
    private var activeScenario: ActivityScenario<MainActivity>? = null

    @Before
    fun setUp() {
        app = CollabTestSupport.app()
        CollabTestSupport.grantPermissions()
    }

    @After
    fun tearDown() {
        runCatching { activeScenario?.close() }
        activeScenario = null
        runBlocking { app.container.closeForTests() }
    }

    @Test
    fun emptyChatHasNoTopBarAndShowsBrandWelcome() {
        reset()
        launchAndWait()

        composeRule.onNodeWithTag("chat_screen").assertExists()
        composeRule.onNodeWithTag("empty_state").assertIsDisplayed()
        composeRule.onNodeWithText("One Collab, one timeline.").assertIsDisplayed()
        composeRule.onAllNodesWithTag("top_bar_title").assertCountEquals(0)
        composeRule.onAllNodesWithTag("top_bar_back").assertCountEquals(0)
        composeRule.onNodeWithTag("composer_input").assertExists()
        composeRule.onNodeWithTag("composer_action_button").assertExists()
    }

    @Test
    fun chatShowsHistoryWithNativeMarkdownAndNoApplicationChrome() {
        reset()
        runBlocking {
            val dao = app.container.stores!!.database.timelineDao()
            dao.upsert(
                TimelineMessageEntity(
                    id = "u1",
                    role = "user",
                    content = "Hello from history",
                    createdAt = 10,
                    status = "complete",
                ),
            )
            dao.upsert(
                TimelineMessageEntity(
                    id = "a1",
                    role = "assistant",
                    content = "**Bold answer** with a list\n\n- one\n- two",
                    createdAt = 20,
                    status = "complete",
                ),
            )
        }
        launchAndWait()

        composeRule.onNodeWithTag("chat_screen").assertExists()
        composeRule.onAllNodesWithTag("top_bar_title").assertCountEquals(0)
        composeRule.onAllNodesWithTag("top_bar_back").assertCountEquals(0)
        waitForText("Hello from history")
        composeRule.onNodeWithText("Hello from history").assertIsDisplayed()
        waitForTag("markdown_text")
        composeRule.onNodeWithTag("markdown_text").assertExists()
        composeRule.onAllNodesWithText("Tasks").assertCountEquals(0)
        composeRule.onAllNodesWithText("Documents").assertCountEquals(0)
        composeRule.onAllNodesWithText("Settings").assertCountEquals(0)
    }

    @Test
    fun functionSheetHasOnlyTasksAndSettingsAndNavigatesToSubPages() {
        reset()
        launchAndWait()
        openFunctions()

        composeRule.onNodeWithTag("function_sheet").assertExists()
        composeRule.onNodeWithTag("function_sheet_grid").assertExists()
        composeRule.onAllNodesWithTag("function_sheet_spacer").assertCountEquals(2)
        assertTrue(
            "Function sheet must not show a title",
            composeRule.onAllNodesWithText("Functions").fetchSemanticsNodes().isEmpty(),
        )
        composeRule.onNodeWithTag("function_item_tasks").assertIsDisplayed()
        composeRule.onNodeWithTag("function_item_settings").assertIsDisplayed()
        composeRule.onAllNodesWithTag("function_item_documents").assertCountEquals(0)
        composeRule.onAllNodesWithTag("function_badge_tasks").assertCountEquals(0)
        composeRule.onNodeWithText("Tasks").assertIsDisplayed()
        composeRule.onNodeWithText("Settings").assertIsDisplayed()
        composeRule.onAllNodesWithText("Documents").assertCountEquals(0)

        composeRule.onNodeWithTag("function_item_tasks").performClick()
        waitForTag("tasks_screen")
        composeRule.onNodeWithTag("tasks_mode_pill").assertIsDisplayed()
        composeRule.onNodeWithText("No tasks yet").assertIsDisplayed()
        composeRule.onNodeWithTag("top_bar_back").performClick()
        waitForTag("chat_screen")

        openFunctions()
        composeRule.onNodeWithTag("function_item_settings").performClick()
        waitForTag("settings_screen")
        composeRule.onNodeWithTag("settings_large_models").assertIsDisplayed()
        composeRule.onNodeWithTag("settings_agent").assertIsDisplayed()
        composeRule.onNodeWithTag("settings_node").assertIsDisplayed()
        composeRule.onNodeWithText("Capabilities").assertIsDisplayed()
        composeRule.onNodeWithTag("settings_wallpaper").assertIsDisplayed()
        composeRule.onNodeWithTag("settings_agent").performClick()
        waitForTag("settings_agents_screen")
        composeRule.onNodeWithTag("agent_row_director").assertIsDisplayed()
        composeRule.onNodeWithTag("agent_row_children").assertIsDisplayed()
        composeRule.onNodeWithTag("agent_row_scheduled").assertIsDisplayed()
        composeRule.onNodeWithTag("agent_row_director").performClick()
        waitForTag("settings_agent_screen")
        composeRule.onNodeWithTag("agent_model_route").assertIsDisplayed()
        composeRule.onNodeWithText("Kimi K3.1 Pro").assertIsDisplayed()
        composeRule.onNodeWithTag("agent_model_route").performClick()
        waitForTag("agent_model_picker_screen")
        composeRule.onNodeWithTag("agent_model_k3.1-pro").assertIsDisplayed()
        composeRule.onNodeWithText("Kimi K3.1 Pro").assertIsDisplayed()
        composeRule.onNodeWithTag("agent_model_deepseek-v4.1-flash")
            .performScrollTo()
            .assertIsDisplayed()
        composeRule.onNodeWithText("DeepSeek V4.1 Flash").assertIsDisplayed()
    }

    @Test
    fun runningTaskBadgeAppearsOnlyWhenRunningWorkersExist() {
        val node = FakeUiNodeGateway()
        node.workers = listOf(
            WorkerSummary(
                id = "w-running",
                name = "Runner",
                title = "Runner",
                status = "running",
                createdAt = 1,
                updatedAt = 1,
            ),
            WorkerSummary(
                id = "w-queued",
                name = "Queued",
                title = "Queued",
                status = "queued",
                createdAt = 2,
                updatedAt = 2,
            ),
        )
        reset(node)
        runBlocking { app.container.stores!!.cache.savePaired(CollabTestSupport.pairedNode()) }
        launchAndWait()
        CollabTestSupport.waitFor("workers synced") {
            app.container.stores!!.workers.snapshot().size == 2
        }
        openFunctions()

        composeRule.onNodeWithTag("function_badge_tasks", useUnmergedTree = true).assertExists()
        composeRule.onNodeWithText("1", useUnmergedTree = true).assertExists()
    }

    @Test
    fun draftAndHistorySurviveActivityRecreation() {
        reset()
        runBlocking {
            app.container.stores!!.database.timelineDao().upsert(
                TimelineMessageEntity(
                    id = "u-rotate",
                    role = "user",
                    content = "History before rotation",
                    createdAt = 5,
                    status = "complete",
                ),
            )
        }
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            activeScenario = scenario
            waitForLoaded(scenario)
            waitForText("History before rotation")
            composeRule.onNodeWithText("History before rotation").assertIsDisplayed()
            composeRule.onNodeWithTag("composer_input").performTextInput("draft across rotation")
            composeRule.waitForIdle()
            assertEquals("draft across rotation", inputText("composer_input"))

            scenario.recreate()
            waitForLoaded(scenario)
            waitForTag("chat_screen")
            waitForText("History before rotation")
            composeRule.onNodeWithText("History before rotation").assertIsDisplayed()
            assertEquals("draft across rotation", inputText("composer_input"))
            activeScenario = null
        }
    }

    @Test
    fun systemDarkAndLightThemeFollowTheDevice() {
        CollabTestSupport.setNightMode("yes")
        try {
            val node = FakeUiNodeGateway()
            runBlocking { app.container.resetForTests(node, FakeUiKimiGateway()) }
            ActivityScenario.launch(MainActivity::class.java).use { scenario ->
                activeScenario = scenario
                scenario.onActivity { activity ->
                    activity.window.clearFlags(WindowManager.LayoutParams.FLAG_SECURE)
                }
                waitForLoaded(scenario)
                waitForPixel("dark chat background") { CollabTestSupport.luminance(it) < 80 }
                openFunctions()
                composeRule.onNodeWithTag("function_item_settings").performClick()
                waitForTag("settings_screen")
                waitForPixel("dark settings background") { CollabTestSupport.luminance(it) < 80 }
                activeScenario = null
            }
            runBlocking { app.container.closeForTests() }
            CollabTestSupport.setNightMode("no")
            runBlocking { app.container.resetForTests(node, FakeUiKimiGateway()) }
            ActivityScenario.launch(MainActivity::class.java).use { scenario ->
                activeScenario = scenario
                scenario.onActivity { activity ->
                    activity.window.clearFlags(WindowManager.LayoutParams.FLAG_SECURE)
                }
                waitForLoaded(scenario)
                waitForPixel("light chat background") { CollabTestSupport.luminance(it) > 180 }
                openFunctions()
                composeRule.onNodeWithTag("function_item_settings").performClick()
                waitForTag("settings_screen")
                waitForPixel("light settings background") { CollabTestSupport.luminance(it) > 180 }
                activeScenario = null
            }
        } finally {
            CollabTestSupport.setNightMode("no")
        }
    }

    private fun reset(node: FakeUiNodeGateway = FakeUiNodeGateway()) {
        assertTrue(
            runBlocking {
                app.container.resetForTests(node, FakeUiKimiGateway())
            },
        )
    }

    private fun launchAndWait(): ActivityScenario<MainActivity> {
        val scenario = ActivityScenario.launch(MainActivity::class.java)
        activeScenario = scenario
        waitForLoaded(scenario)
        composeRule.waitForIdle()
        return scenario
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
            composeRule.onAllNodesWithText(text, useUnmergedTree = true)
                .fetchSemanticsNodes().isNotEmpty()
        }
        composeRule.waitForIdle()
    }

    private fun inputText(tag: String): String {
        val node = composeRule.onNodeWithTag(tag).fetchSemanticsNode()
        return node.config.getOrNull(SemanticsProperties.EditableText)?.text
            ?: node.config.getOrNull(SemanticsProperties.Text)?.joinToString("") { it.text }
            ?: ""
    }

    private fun waitForPixel(description: String, predicate: (Int) -> Boolean) {
        CollabTestSupport.waitFor(description) {
            runCatching {
                predicate(CollabTestSupport.screenshotPixel(0.9f, 0.5f))
            }.getOrDefault(false)
        }
    }
}
