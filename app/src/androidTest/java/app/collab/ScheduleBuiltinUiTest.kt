package app.collab

import android.graphics.Bitmap
import android.os.SystemClock
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.assertTextEquals
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.junit4.createEmptyComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollToNode
import androidx.lifecycle.ViewModelProvider
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import app.collab.data.ScheduleStore
import app.collab.schedule.ScheduleEntry
import java.io.File
import java.io.FileOutputStream
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class ScheduleBuiltinUiTest {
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
        runCatching { scenario?.close() }
        scenario = null
        runCatching { runBlocking { app.container.closeForTests() } }
        CollabTestSupport.shell("settings put system font_scale 1.0")
        CollabTestSupport.shell(
            "cmd locale set-app-locales ${CollabTestSupport.PACKAGE_NAME} --locales en-US",
        )
        SystemClock.sleep(300)
    }

    @Test
    fun schedulesTabShowsReadOnlyBuiltinBadgeAndNoEditControls() {
        assertTrue(runBlocking { app.container.resetForTests(FakeUiNodeGateway(), FakeUiKimiGateway()) })
        val builtinId = ScheduleStore.BUILTIN_CONSOLIDATE_ID
        val seeded = runBlocking { app.container.stores!!.schedules.get(builtinId) }
        assertNotNull("builtin schedule must be seeded on app start", seeded)
        assertTrue(seeded!!.builtin)
        assertEquals(ScheduleEntry.KIND_DAILY, seeded.kind)
        assertEquals("03:30", seeded.localTime)

        launch()
        CollabTestSupport.waitFor("builtin schedule in UI state") {
            viewModel.uiState.value.schedules.any { it.id == builtinId && it.builtin }
        }
        runOnMain { viewModel.navigate(AppRoute.Tasks) }
        waitForTag("tasks_screen")
        composeRule.onNodeWithTag("tasks_mode_schedules").performClick()
        waitForTag("schedules_section")
        composeRule.onNodeWithTag("tasks_mode_schedules").assertIsSelected()
        composeRule.onNodeWithText("即将运行").assertIsDisplayed()
        composeRule.onNodeWithTag("tasks_list")
            .performScrollToNode(hasTestTag("schedule_row_$builtinId"))
        composeRule.onNodeWithTag("schedule_row_$builtinId").assertIsDisplayed()
        composeRule.onNodeWithTag("schedule_builtin_badge_$builtinId").assertIsDisplayed()
        composeRule.onNodeWithText("整理记忆").assertIsDisplayed()
        composeRule.onNodeWithText("内置 · 每天").assertIsDisplayed()
        composeRule.onNodeWithText("下次运行").assertIsDisplayed()
        composeRule.onNodeWithTag("schedule_last_status_$builtinId")
            .assertTextEquals("已排期")
            .assertIsDisplayed()
        composeRule.onNodeWithTag("schedule_idle_$builtinId").assertIsDisplayed()
        composeRule.onNodeWithText("等待首次运行").assertIsDisplayed()
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        composeRule.onNodeWithTag("schedule_prompt_$builtinId")
            .assertIsDisplayed()
            .assertTextEquals(context.getString(R.string.schedule_builtin_consolidate_desc))
        assertTrue(
            "builtin schedule shows a short description instead of the internal instruction prompt",
            composeRule.onAllNodesWithTag("schedule_prompt_toggle_$builtinId")
                .fetchSemanticsNodes().isEmpty(),
        )
        assertTrue(
            "schedule cards are view-only",
            listOf(
                "schedule_switch_$builtinId",
                "schedule_time_edit_$builtinId",
                "schedule_delete_$builtinId",
                "schedule_time_dialog",
            ).all { tag -> composeRule.onAllNodesWithTag(tag).fetchSemanticsNodes().isEmpty() },
        )
        assertFalse(runBlocking { app.container.stores!!.schedules.get(builtinId)!!.enabled.not() })

        composeRule.waitForIdle()
        SystemClock.sleep(400)
        capture("schedule_builtin")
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
        CollabTestSupport.shell("mkdir -p /sdcard/Pictures/collab-screenshots-v3")
        CollabTestSupport.shell("screencap -p /sdcard/Pictures/collab-screenshots-v3/$name.png")
        val dirs = listOfNotNull(
            File(context.getExternalFilesDir(null) ?: context.filesDir, "screenshots"),
            context.getExternalMediaDirs().firstOrNull()?.let { File(it, "files/screenshots") },
            mediaDir,
            File("/storage/emulated/0/Android/media/${context.packageName}/files/screenshots"),
        ).distinct()
        for (dir in dirs) {
            dir.mkdirs()
            FileOutputStream(File(dir, "$name.png")).use { out ->
                bitmap.compress(Bitmap.CompressFormat.PNG, 100, out)
            }
        }
        val listing = CollabTestSupport.shell("ls -l ${mediaDir.absolutePath}")
        assertTrue(
            "screenshot not written: pkg=${context.packageName} " +
                dirs.joinToString { "${it.absolutePath}:${File(it, "$name.png").isFile}" } +
                " shell=$listing",
            File(mediaDir, "$name.png").isFile && listing.contains("$name.png"),
        )
    }
}
