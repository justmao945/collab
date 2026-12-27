package app.collab

import android.graphics.Bitmap
import android.os.Build
import android.os.SystemClock
import android.view.WindowManager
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
import androidx.test.espresso.Espresso.closeSoftKeyboard
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import app.collab.db.TimelineMessageEntity
import app.collab.model.AgentSettings
import app.collab.model.NodeAgent
import app.collab.model.NodeAgentDetail
import app.collab.model.NodeAgentTool
import app.collab.model.ProjectInfo
import app.collab.model.WorkerCounts
import app.collab.model.WorkerSummary
import app.collab.model.WorkerUsage
import java.io.File
import java.io.FileOutputStream
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/**
 * Deterministic visual capture fixture: seeds fake stores (no provider or Agent Node credentials),
 * clears FLAG_SECURE only for the test window, and writes screenshots to the app's external files
 * directory. Pass -e screenshotPrefix=before|after to label a run.
 */
@RunWith(AndroidJUnit4::class)
class ScreenshotFixtureTest {
    @get:Rule
    val composeRule = createEmptyComposeRule()

    private lateinit var app: CollabApplication
    private var scenario: ActivityScenario<MainActivity>? = null
    private lateinit var viewModel: CollabViewModel
    private val prefix: String
        get() = InstrumentationRegistry.getArguments().getString("screenshotPrefix") ?: "shot"

    private val projects = listOf(
        ProjectInfo(id = "proj-collab", name = "Collab App", root = "/work/collab", activeWorkers = 1),
    )
    private val agents = listOf(
        NodeAgent(
            id = "task",
            name = "Task",
            description = "Implementation and UI polish",
            provider = "kimi",
            modelAlias = "k3.1-pro",
            modelName = "Kimi K3.1 Pro",
            modelId = "k3.1-pro",
            effort = "high",
            revision = 3,
        ),
    )
    private val agentDetails = mapOf(
        "task" to NodeAgentDetail(
            id = "task",
            name = "Task",
            description = "Implementation and UI polish",
            provider = "kimi",
            modelAlias = "k3.1-pro",
            modelName = "Kimi K3.1 Pro",
            modelId = "k3.1-pro",
            effort = "high",
            revision = 3,
            contextWindow = 1_048_576,
            contextThresholdPercent = 50,
            prompt = "Built-in read-only child agent prompt.",
            tools = listOf(
                NodeAgentTool("read", "Read a file"),
                NodeAgentTool("bash", "Run a command"),
            ),
        ),
    )
    private val workers = listOf(
        WorkerSummary(
            id = "w-builder",
            projectId = "proj-collab",
            projectName = "Collab App",
            profileId = "p-builder",
            profileName = "Builder",
            profileRevision = 3,
            name = "Builder",
            modelAlias = "k3.1-pro",
            modelName = "Kimi K3.1 Pro",
            effort = "high",
            status = "running",
            currentActivity = "Refining the settings layout",
            turn = 4,
            createdAt = 1_766_000_000_000,
            updatedAt = 1_766_000_180_000,
            elapsedMs = 180_000,
            usage = WorkerUsage(
                contextTokens = 12_345,
                contextWindow = 1_048_576,
                inputTokens = 15_200,
                outputTokens = 2_450,
                cachedInputTokens = 7_600,
                requests = 6,
                outputTokensPerSecond = 31.5,
            ),
            counts = WorkerCounts(changedFiles = 3, testEvidence = 2),
        ),
        WorkerSummary(
            id = "w-research",
            projectId = "proj-collab",
            projectName = "Collab App",
            profileId = "p-research",
            profileName = "Researcher",
            profileRevision = 2,
            name = "Researcher",
            modelAlias = "deepseek-v4.1-flash",
            modelName = "DeepSeek V4.1 Flash",
            effort = "low",
            status = "idle",
            turn = 6,
            createdAt = 1_765_999_000_000,
            updatedAt = 1_766_000_090_000,
            elapsedMs = 90_000,
            usage = WorkerUsage(
                contextTokens = 8_400,
                contextWindow = 1_048_576,
                inputTokens = 6_200,
                outputTokens = 980,
                cachedInputTokens = 3_100,
                requests = 3,
                outputTokensPerSecond = 24.0,
            ),
            counts = WorkerCounts(changedFiles = 1, testEvidence = 1),
        ),
    )

    @Before
    fun setUp() {
        app = CollabTestSupport.app()
        CollabTestSupport.grantPermissions()
        shell("input keyevent KEYCODE_WAKEUP")
        shell("wm dismiss-keyguard")
    }

    @After
    fun tearDown() {
        closeScenario()
        runCatching { CollabTestSupport.setNightMode("no") }
        runCatching { shell("wm size reset") }
        runCatching { setLocale("en-US") }
        runCatching { runBlocking { app.container.closeForTests() } }
    }

    @Test
    fun captureUiStates() {
        assumeTrue(
            "Per-app locale switching requires Android 13+",
            Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU,
        )
        setLocale("en-US")
        CollabTestSupport.setNightMode("no")
        shell("wm size reset")

        seedAll()
        launchAndWait(expectTimeline = false)
        waitForTag("empty_state")
        capture("01-empty-light")

        seedTimeline()
        waitForTag("markdown_text")
        waitForTag("timeline_task")
        capture("02-chat-light")

        openFunctions()
        capture("03-functions-light")

        composeRule.onNodeWithTag("function_item_tasks").performClick()
        waitForTag("tasks_screen")
        waitForText("Chat plan")
        capture("04-tasks-light")
        composeRule.onNodeWithTag("worker_card_open_w-builder").performClick()
        waitForTag("worker_detail_screen")
        waitForTag("worker_detail_status")
        capture("04b-worker-detail-light")
        back()
        waitForTag("tasks_screen")
        back()
        waitForTag("chat_screen")

        openFunctions()
        composeRule.onNodeWithTag("function_item_settings").performClick()
        waitForTag("settings_screen")
        capture("07-settings-light")

        composeRule.onNodeWithTag("settings_large_models").performClick()
        waitForTag("large_models_screen")
        capture("08-large-models-light")
        composeRule.onNodeWithTag("provider_row_kimi").performClick()
        waitForTag("provider_detail_screen")
        waitForTag("kimi_key_input")
        capture("08b-provider-detail-light")
        back()
        waitForTag("large_models_screen")
        back()
        waitForTag("settings_screen")

        composeRule.onNodeWithTag("settings_agent").performClick()
        waitForTag("settings_agents_screen")
        capture("09-agents-light")
        composeRule.onNodeWithTag("agent_row_director").performClick()
        waitForTag("settings_agent_screen")
        capture("09a-agent-light")
        composeRule.onNodeWithTag("agent_model_route").performClick()
        waitForTag("agent_model_picker_screen")
        capture("09a2-agent-model-light")
        back()
        waitForTag("settings_agent_screen")
        back()
        waitForTag("settings_agents_screen")
        composeRule.onNodeWithTag("agent_row_children").performClick()
        waitForTag("settings_child_agents_screen")
        waitForText("Task")
        capture("09b-child-agents-light")
        composeRule.onNodeWithTag("child_agent_row_task").performClick()
        waitForTag("settings_child_agent_detail_screen")
        waitForTag("child_agent_detail_summary")
        capture("09c-child-agent-detail-light")
        back()
        waitForTag("settings_child_agents_screen")
        back()
        waitForTag("settings_agents_screen")
        back()
        waitForTag("settings_screen")

        composeRule.onNodeWithTag("settings_wallpaper").performClick()
        waitForTag("settings_wallpaper_screen")
        capture("09d-wallpaper-light")
        back()
        waitForTag("settings_screen")

        composeRule.onNodeWithTag("settings_node").performClick()
        waitForTag("settings_node_screen")
        capture("10-node-light")
        back()
        waitForTag("settings_screen")
        back()
        waitForTag("chat_screen")
        closeScenario()

        CollabTestSupport.setNightMode("yes")
        launchAndWait(expectTimeline = true)
        waitForTag("markdown_text")
        capture("11-chat-dark")
        openFunctions()
        capture("12-functions-dark")
        composeRule.onNodeWithTag("function_item_settings").performClick()
        waitForTag("settings_screen")
        capture("13-settings-dark")
        composeRule.onNodeWithTag("settings_large_models").performClick()
        waitForTag("large_models_screen")
        capture("14-large-models-dark")
        closeScenario()
        CollabTestSupport.setNightMode("no")

        shell("wm size 840x1867")
        SystemClock.sleep(700)
        launchAndWait(expectTimeline = true)
        waitForTag("markdown_text")
        capture("15-chat-narrow-light")
        openFunctions()
        capture("16-functions-narrow-light")
        composeRule.onNodeWithTag("function_item_tasks").performClick()
        waitForTag("tasks_screen")
        capture("17-tasks-narrow-light")
        closeScenario()
        shell("wm size reset")
        SystemClock.sleep(700)

        shell("wm size 1080x1200")
        SystemClock.sleep(700)
        launchAndWait(expectTimeline = true)
        waitForTag("markdown_text")
        capture("18-chat-half-light")
        openFunctions()
        capture("19-functions-half-light")
        closeScenario()
        shell("wm size reset")
        SystemClock.sleep(700)

        launchAndWait(expectTimeline = true)
        waitForTag("markdown_text")
        composeRule.onNodeWithTag("composer_input").performClick()
        composeRule.onNodeWithTag("composer_input").performTextInput("Draft a launch checklist")
        SystemClock.sleep(900)
        capture("20-composer-keyboard-light")
        closeSoftKeyboard()
        closeScenario()

        setLocale("zh-CN")
        launchAndWait(expectTimeline = true)
        waitForTag("timeline_list")
        runBlocking {
            val dao = app.container.stores!!.database.timelineDao()
            dao.upsert(
                TimelineMessageEntity(
                    id = "zh-u1",
                    role = "user",
                    content = "帮我检查移动端设置页，并准备发布清单。",
                    createdAt = 60,
                    status = "complete",
                ),
            )
            dao.upsert(
                TimelineMessageEntity(
                    id = "zh-a1",
                    role = "assistant",
                    content = "已安排 **Builder** 优化设置页排版，并整理了 **发布清单**。\n\n" +
                        "- 检查浅色与深色对比度\n" +
                        "- 确认中文长文本不溢出",
                    createdAt = 70,
                    status = "complete",
                ),
            )
        }
        SystemClock.sleep(900)
        composeRule.waitForIdle()
        capture("21-chat-zh")
        openFunctions()
        capture("22-functions-zh")
        composeRule.onNodeWithTag("function_item_settings").performClick()
        waitForTag("settings_screen")
        capture("23-settings-zh")
        closeScenario()
        setLocale("en-US")
    }

    private fun seedAll() {
        val gateway = FakeUiNodeGateway().apply {
            this.projects = this@ScreenshotFixtureTest.projects
            this.agents = this@ScreenshotFixtureTest.agents
            this.agentDetails = this@ScreenshotFixtureTest.agentDetails
            this.workers = this@ScreenshotFixtureTest.workers
        }
        assertTrue(runBlocking { app.container.resetForTests(gateway, FakeUiKimiGateway()) })
        runBlocking {
            val stores = app.container.stores!!
            stores.cache.savePaired(CollabTestSupport.pairedNode())
            stores.settings.saveApiKey("sk-demo-local-only")
            stores.settings.saveAgentSettings(
                AgentSettings(
                    effort = "high",
                    contextThresholdPercent = 62,
                ),
            )
            stores.todos.add("Draft the offline sync spec").also {
                stores.todos.update(it.id, done = true)
            }
            stores.todos.add("Polish the mobile chat composer")
            stores.todos.add("Verify release signing")
        }
    }

    private fun seedTimeline() {
        runBlocking {
            val dao = app.container.stores!!.database.timelineDao()
            dao.upsert(
                TimelineMessageEntity(
                    id = "u1",
                    role = "user",
                    content = "Audit the mobile settings screens before we ship.",
                    createdAt = 10,
                    status = "complete",
                ),
            )
            dao.upsert(
                TimelineMessageEntity(
                    id = "a1",
                    role = "assistant",
                    content = "I reviewed the flow. Three changes will make it calmer:\n\n" +
                        "- Group controls under short section labels\n" +
                        "- Keep one primary action per screen\n" +
                        "- Move destructive actions below a quiet divider",
                    createdAt = 20,
                    status = "complete",
                ),
            )
            dao.upsert(
                TimelineMessageEntity(
                    id = "u2",
                    role = "user",
                    content = "Delegate the layout pass and prepare a release checklist.",
                    createdAt = 30,
                    status = "complete",
                ),
            )
            dao.upsert(
                TimelineMessageEntity(
                    id = "a2",
                    role = "assistant",
                    content = "Builder is on the layout pass. I prepared **Release checklist**.",
                    createdAt = 40,
                    status = "complete",
                ),
            )
            dao.upsert(
                TimelineMessageEntity(
                    id = "task1",
                    role = "task",
                    kind = "task",
                    content = "Refine the mobile chat composer and quieter settings layout.",
                    createdAt = 50,
                    status = "running",
                    refId = "w-builder",
                    title = "Builder",
                ),
            )
        }
    }

    private fun launchAndWait(expectTimeline: Boolean) {
        val launched = ActivityScenario.launch(MainActivity::class.java)
        scenario = launched
        launched.onActivity { activity ->
            activity.window.clearFlags(WindowManager.LayoutParams.FLAG_SECURE)
            viewModel = ViewModelProvider(activity)[CollabViewModel::class.java]
        }
        CollabTestSupport.waitFor("ui loaded") {
            !viewModel.uiState.value.loading
        }
        CollabTestSupport.waitFor("fixture cache") {
            val state = viewModel.uiState.value
            state.workers.isNotEmpty() && state.agents.isNotEmpty() && state.todo.isNotEmpty()
        }
        if (expectTimeline) {
            CollabTestSupport.waitFor("fixture timeline") {
                viewModel.uiState.value.timeline.isNotEmpty()
            }
        }
        composeRule.waitForIdle()
    }

    private fun closeScenario() {
        runCatching { closeSoftKeyboard() }
        runCatching { scenario?.close() }
        scenario = null
    }

    private fun openFunctions() {
        composeRule.onNodeWithTag("composer_functions_button").performClick()
        waitForTag("function_sheet")
    }

    private fun back() {
        scenario?.onActivity { activity ->
            activity.onBackPressedDispatcher.onBackPressed()
        }
        composeRule.waitForIdle()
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

    private fun capture(name: String) {
        composeRule.waitForIdle()
        SystemClock.sleep(350)
        InstrumentationRegistry.getInstrumentation().waitForIdleSync()
        val bitmap = InstrumentationRegistry.getInstrumentation().uiAutomation.takeScreenshot()
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val dir = File(context.getExternalFilesDir(null) ?: context.filesDir, "screenshots")
        dir.mkdirs()
        FileOutputStream(File(dir, "${prefix}_$name.png")).use { out ->
            bitmap.compress(Bitmap.CompressFormat.PNG, 100, out)
        }
    }

    private fun setLocale(tag: String) {
        val locale = if (tag == "zh-CN") "zh-CN" else "en-US"
        shell("cmd locale set-app-locales ${CollabTestSupport.PACKAGE_NAME} --locales $locale")
        CollabTestSupport.waitFor("app locale $locale") {
            shell("cmd locale get-app-locales ${CollabTestSupport.PACKAGE_NAME}").contains(locale)
        }
        SystemClock.sleep(500)
    }

    private fun shell(command: String): String = CollabTestSupport.shell(command)
}
