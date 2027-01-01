package app.collab

import android.graphics.Bitmap
import android.os.SystemClock
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertTextEquals
import androidx.compose.ui.test.junit4.createEmptyComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.lifecycle.ViewModelProvider
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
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

/** Captures the Craft-style schedule cards in zh-CN for light/dark, clamped/expanded. */
@RunWith(AndroidJUnit4::class)
class ScheduleCardScreenshotTest {
    @get:Rule
    val composeRule = createEmptyComposeRule()

    private lateinit var app: CollabApplication
    private lateinit var viewModel: CollabViewModel
    private var scenario: ActivityScenario<MainActivity>? = null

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
        runCatching { CollabTestSupport.setNightMode("no") }
        CollabTestSupport.shell("settings put system font_scale 1.0")
        CollabTestSupport.shell(
            "cmd locale set-app-locales ${CollabTestSupport.PACKAGE_NAME} --locales en-US",
        )
        SystemClock.sleep(300)
    }

    @Test
    fun schedulesCaptureCraftCardsInLightAndDark() {
        val longPrompt = "检查仓库中的未提交改动并汇总风险，同时列出所有需要人工确认的阻塞项和下一步建议，" +
            "确保第二天早上可以直接开始处理，并在完成后附上简洁的结论、验证步骤与后续跟进事项。"
        val longReport = buildString {
            appendLine("巡检完成：发现 3 个未提交文件，2 个过期分支，1 个待合并的修复。")
            repeat(8) { index ->
                appendLine("第 ${index + 1} 项：工作区保持干净，全部测试通过，依赖清单没有变化，也没有发现新的告警。")
            }
            append("建议：在下次发布前归档旧分支，并安排一次依赖升级检查。")
        }.trim()
        assertTrue("prompt fixture must exceed the 80-char clamp", longPrompt.length > 80)
        assertTrue("report fixture must exceed the 260-char clamp", longReport.length > 260)

        for ((theme, night) in listOf("light" to "no", "dark" to "yes")) {
            closeScenario()
            CollabTestSupport.setNightMode(night)
            assertTrue(runBlocking { app.container.resetForTests(FakeUiNodeGateway(), FakeUiKimiGateway()) })
            val ids = runBlocking {
                val store = app.container.stores!!.schedules
                val builtin = store.ensureBuiltin()
                val report = store.add(
                    ScheduleEntry(
                        name = "每日代码巡检",
                        prompt = longPrompt,
                        kind = ScheduleEntry.KIND_DAILY,
                        localTime = "09:30",
                        lastRunAt = System.currentTimeMillis() - 3_600_000L,
                        lastStatus = ScheduleEntry.STATUS_SUCCESS,
                        lastReport = longReport,
                    ),
                )
                val paused = store.add(
                    ScheduleEntry(
                        name = "每两小时检查",
                        prompt = "查看运行中的子任务并汇报进度。",
                        kind = ScheduleEntry.KIND_INTERVAL,
                        everyMinutes = 120,
                        lastRunAt = System.currentTimeMillis() - 86_400_000L,
                        lastStatus = ScheduleEntry.STATUS_SUCCESS,
                    ),
                )
                store.setEnabled(paused.id, false)
                Triple(builtin.id, report.id, paused.id)
            }
            val (builtinId, reportId, pausedId) = ids
            launch()
            CollabTestSupport.waitFor("schedules loaded") {
                viewModel.uiState.value.schedules.size >= 3
            }
            runOnMain { viewModel.navigate(AppRoute.Tasks) }
            waitForTag("tasks_screen")
            composeRule.onNodeWithTag("tasks_mode_schedules").performClick()
            waitForTag("schedules_section")
            composeRule.waitForIdle()
            SystemClock.sleep(400)
            capture("schedules_${theme}_collapsed")

            composeRule.onNodeWithTag("schedule_row_$builtinId").performScrollTo().assertIsDisplayed()
            composeRule.onNodeWithTag("schedule_last_status_$builtinId")
                .assertTextEquals("已排期")
                .assertIsDisplayed()
            composeRule.onNodeWithText("内置 · 每天").assertIsDisplayed()
            composeRule.onNodeWithText("等待首次运行").assertIsDisplayed()

            composeRule.onNodeWithTag("schedule_row_$reportId").performScrollTo().assertIsDisplayed()
            composeRule.onNodeWithTag("schedule_last_report_$reportId").performScrollTo().assertIsDisplayed()
            composeRule.onNodeWithTag("schedule_last_report_toggle_$reportId")
                .performScrollTo()
                .assertTextEquals("展开")
                .assertIsDisplayed()

            composeRule.onNodeWithTag("schedule_prompt_toggle_$reportId")
                .performScrollTo()
                .assertTextEquals("展开")
                .performClick()
            composeRule.onNodeWithTag("schedule_prompt_toggle_$reportId")
                .assertTextEquals("收起")
            composeRule.onNodeWithTag("schedule_last_report_toggle_$reportId")
                .performScrollTo()
                .assertTextEquals("展开")
                .performClick()
            composeRule.onNodeWithTag("schedule_last_report_toggle_$reportId")
                .assertTextEquals("收起")
            composeRule.waitForIdle()
            composeRule.onNodeWithTag("schedule_row_$reportId").performScrollTo()
            composeRule.waitForIdle()
            SystemClock.sleep(400)
            capture("schedules_${theme}_expanded")

            // Collapse both toggles again before photographing the paused card below.
            composeRule.onNodeWithTag("schedule_prompt_toggle_$reportId")
                .performScrollTo()
                .assertTextEquals("收起")
                .performClick()
            composeRule.onNodeWithTag("schedule_last_report_toggle_$reportId")
                .performScrollTo()
                .assertTextEquals("收起")
                .performClick()
            composeRule.onNodeWithTag("schedule_row_$pausedId").performScrollTo().assertIsDisplayed()
            composeRule.onNodeWithTag("schedule_last_status_$pausedId")
                .assertTextEquals("已暂停")
                .assertIsDisplayed()
            composeRule.onNodeWithText("每 2 小时").assertIsDisplayed()
            composeRule.onNodeWithText("上次运行").assertIsDisplayed()
            composeRule.onNodeWithTag("schedule_idle_$pausedId").performScrollTo().assertIsDisplayed()
            composeRule.waitForIdle()
            SystemClock.sleep(300)
            capture("schedules_${theme}_paused")
            closeScenario()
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

    private fun runOnMain(block: () -> Unit) {
        scenario?.onActivity { block() } ?: block()
    }

    private fun waitForTag(tag: String) {
        composeRule.waitUntil(10_000) {
            composeRule.onAllNodesWithTag(tag).fetchSemanticsNodes().isNotEmpty()
        }
        composeRule.waitForIdle()
    }

    private fun capture(name: String) {
        composeRule.waitForIdle()
        SystemClock.sleep(350)
        InstrumentationRegistry.getInstrumentation().waitForIdleSync()
        val bitmap = InstrumentationRegistry.getInstrumentation().uiAutomation.takeScreenshot()
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val mediaDir = File("/sdcard/Android/media/${context.packageName}/files/screenshots")
        CollabTestSupport.shell("mkdir -p ${mediaDir.absolutePath}")
        CollabTestSupport.shell("screencap -p ${File(mediaDir, "$name.png").absolutePath}")
        // The connected test task uninstalls the app afterwards, so also publish to shared Pictures.
        CollabTestSupport.shell("mkdir -p /sdcard/Pictures/collab-screenshots-v3")
        CollabTestSupport.shell("screencap -p /sdcard/Pictures/collab-screenshots-v3/$name.png")
        val dirs = listOfNotNull(
            File(context.getExternalFilesDir(null) ?: context.filesDir, "screenshots"),
            context.getExternalMediaDirs().firstOrNull()?.let { File(it, "files/screenshots") },
            mediaDir,
        ).distinct()
        for (dir in dirs) {
            dir.mkdirs()
            FileOutputStream(File(dir, "$name.png")).use { out ->
                bitmap.compress(Bitmap.CompressFormat.PNG, 100, out)
            }
        }
        val listing = CollabTestSupport.shell("ls -l ${mediaDir.absolutePath}")
        assertTrue(
            "screenshot not written: $name shell=$listing",
            File(mediaDir, "$name.png").isFile && listing.contains("$name.png"),
        )
    }
}
