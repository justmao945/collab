package app.collab

import android.graphics.Bitmap
import android.os.SystemClock
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.junit4.createEmptyComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performScrollToNode
import androidx.compose.ui.test.performTextInput
import androidx.lifecycle.ViewModelProvider
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import app.collab.model.ModelCompletion
import app.collab.model.ModelToolCall
import app.collab.model.ProjectInfo
import app.collab.schedule.ScheduleEntry
import java.io.File
import java.io.FileOutputStream
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/** Captures zh-CN + font_scale 1.15 screenshots of Director enhancements (app/build/screenshots-director). */
@RunWith(AndroidJUnit4::class)
class DirectorScreenshotsTest {
    @get:Rule
    val composeRule = createEmptyComposeRule()

    private lateinit var app: CollabApplication
    private lateinit var viewModel: CollabViewModel
    private var scenario: ActivityScenario<MainActivity>? = null
    private val tag = System.currentTimeMillis().toString().takeLast(5)

    @Before
    fun setUp() {
        app = CollabTestSupport.app()
        CollabTestSupport.grantPermissions()
        CollabTestSupport.shell("settings put system font_scale 1.15")
        CollabTestSupport.shell(
            "cmd locale set-app-locales ${CollabTestSupport.PACKAGE_NAME} --locales zh-CN",
        )
        CollabTestSupport.waitFor("app locale zh-CN") {
            CollabTestSupport.shell(
                "cmd locale get-app-locales ${CollabTestSupport.PACKAGE_NAME}",
            ).contains("zh-CN")
        }
        SystemClock.sleep(600)
    }

    @After
    fun tearDown() {
        closeScenario()
        runCatching { runBlocking { app.container.closeForTests() } }
        CollabTestSupport.shell("settings put system font_scale 1.0")
        CollabTestSupport.shell(
            "cmd locale set-app-locales ${CollabTestSupport.PACKAGE_NAME} --locales en-US",
        )
        SystemClock.sleep(300)
    }

    @Test
    fun captureStopApprovalSchedulesAndMemory() {
        captureStopButton()
        captureApprovalDialog()
        captureSchedules()
        captureMemorySettings()
    }

    private fun captureStopButton() {
        val kimi = BlockingUiKimiGateway("正在整理完整回答，稍等片刻…")
        runBlocking {
            app.container.resetForTests(FakeUiNodeGateway(), kimi)
            app.container.stores!!.settings.saveApiKey("test-key")
        }
        launch()
        waitForKeyPresent()
        composeRule.onNodeWithTag("composer_input").performTextInput("帮我规划这个项目")
        composeRule.waitForIdle()
        composeRule.onNodeWithTag("composer_action_button").performClick()
        waitForTag("composer_stop_button")
        CollabTestSupport.waitFor("partial stream visible") {
            viewModel.uiState.value.streamingText.isNotEmpty()
        }
        capture("director_stop")
        composeRule.onNodeWithTag("composer_stop_button").performClick()
        CollabTestSupport.waitFor("stopped") { !viewModel.uiState.value.directorActive }
        closeScenario()
    }

    private fun captureApprovalDialog() {
        val gateway = FakeUiNodeGateway().apply {
            projects = listOf(ProjectInfo("proj", "Collab App", "/work", 0))
            agents = fakeNodeAgents()
        }
        val kimi = FakeUiKimiGateway().apply {
            enqueue(
                ModelCompletion(
                    content = null,
                    reasoning = "委派任务",
                    toolCalls = listOf(
                        ModelToolCall(
                            "call_task",
                            "task",
                            """{"projectId":"proj","tier":"good","brief":"实现账单页面的金额格式化并补充单元测试"}""",
                        ),
                    ),
                    usage = null,
                    finishReason = "tool_calls",
                ),
            )
        }
        runBlocking {
            app.container.resetForTests(gateway, kimi)
            val stores = app.container.stores!!
            stores.cache.savePaired(CollabTestSupport.pairedNode())
            stores.settings.saveApiKey("test-key")
        }
        launch()
        waitForKeyPresent()
        composeRule.onNodeWithTag("composer_input").performTextInput("帮我实现账单页面")
        composeRule.waitForIdle()
        composeRule.onNodeWithTag("composer_action_button").performClick()
        waitForTag("approval_dialog")
        composeRule.waitForIdle()
        capture("director_approval")
        composeRule.onNodeWithTag("approval_decline").performClick()
        waitForTagGone("approval_dialog")
        CollabTestSupport.waitFor("idle") { !viewModel.uiState.value.directorActive }
        closeScenario()
    }

    private fun captureSchedules() {
        runBlocking {
            app.container.resetForTests(FakeUiNodeGateway(), FakeUiKimiGateway())
            val schedules = app.container.stores!!.schedules
            val daily = schedules.add(
                ScheduleEntry(
                    name = "每日代码巡检",
                    prompt = "检查仓库中的未提交改动并汇总风险",
                    kind = ScheduleEntry.KIND_DAILY,
                    localTime = "09:30",
                ),
            )
            schedules.add(
                ScheduleEntry(
                    name = "每小时任务检查",
                    prompt = "查看运行中的子任务并汇报进度",
                    kind = ScheduleEntry.KIND_INTERVAL,
                    everyMinutes = 60,
                ),
            )
            schedules.markStatus(daily.id, ScheduleEntry.STATUS_SUCCESS)
        }
        launch()
        CollabTestSupport.waitFor("schedules loaded") {
            viewModel.uiState.value.schedules.size >= 2
        }
        composeRule.onNodeWithTag("composer_functions_button").performClick()
        waitForTag("function_sheet")
        composeRule.onNodeWithTag("function_item_tasks").performClick()
        waitForTag("tasks_screen")
        composeRule.onNodeWithTag("tasks_list").performScrollToNode(hasTestTag("schedules_section"))
        composeRule.waitForIdle()
        capture("director_schedules")
        closeScenario()
    }

    private fun captureMemorySettings() {
        runBlocking {
            app.container.resetForTests(FakeUiNodeGateway(), FakeUiKimiGateway())
            val stores = app.container.stores!!
            stores.cache.savePaired(CollabTestSupport.pairedNode())
            stores.memory.write("回答风格", "先给结论，再给要点", null)
            stores.memory.write("计费规则", "金额统一以分为单位存储", "proj-a")
        }
        launch()
        CollabTestSupport.waitFor("memory loaded") {
            viewModel.uiState.value.memory.global.isNotEmpty()
        }
        composeRule.onNodeWithTag("composer_functions_button").performClick()
        waitForTag("function_sheet")
        composeRule.onNodeWithTag("function_item_settings").performClick()
        waitForTag("settings_screen")
        composeRule.onNodeWithTag("settings_agent").performClick()
        waitForTag("settings_agents_screen")
        composeRule.onNodeWithTag("agent_row_director").performClick()
        waitForTag("settings_agent_screen")
        composeRule.onNodeWithTag("agent_token_budget_field").performScrollTo()
        composeRule.waitForIdle()
        capture("director_approval_budget")
        composeRule.onNodeWithTag("director_memory_section").performScrollTo()
        composeRule.waitForIdle()
        capture("director_memory")
        closeScenario()
    }

    private fun waitForKeyPresent() {
        CollabTestSupport.waitFor("api key present") {
            val state = viewModel.uiState.value
            state.providerKeyPresent[state.agentSettings.model.providerId] == true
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
        composeRule.waitForIdle()
    }

    private fun closeScenario() {
        runCatching { scenario?.close() }
        scenario = null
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

    private fun capture(name: String) {
        composeRule.waitForIdle()
        SystemClock.sleep(400)
        InstrumentationRegistry.getInstrumentation().waitForIdleSync()
        val bitmap = InstrumentationRegistry.getInstrumentation().uiAutomation.takeScreenshot()
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val dir = File(context.getExternalFilesDir(null) ?: context.filesDir, "screenshots-director")
        dir.mkdirs()
        FileOutputStream(File(dir, "${tag}_$name.png")).use { out ->
            bitmap.compress(Bitmap.CompressFormat.PNG, 100, out)
        }
    }
}
