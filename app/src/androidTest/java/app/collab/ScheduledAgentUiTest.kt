package app.collab

import android.graphics.Bitmap
import android.os.SystemClock
import android.view.WindowManager
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertTextEquals
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.junit4.createEmptyComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performScrollToNode
import androidx.lifecycle.ViewModelProvider
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import app.collab.data.ScheduleStore
import app.collab.provider.ProviderCatalog
import app.collab.schedule.MEMORY_CONSOLIDATION_SYSTEM_PROMPT
import app.collab.schedule.SCHEDULED_AGENT_SYSTEM_PROMPT
import app.collab.schedule.ScheduledAgentModelConfig
import java.io.File
import java.io.FileOutputStream
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class ScheduledAgentUiTest {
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
        runCatching { CollabTestSupport.setNightMode("no") }
        runCatching { CollabTestSupport.shell("settings put system font_scale 1.0") }
        runCatching {
            CollabTestSupport.shell(
                "cmd locale set-app-locales ${CollabTestSupport.PACKAGE_NAME} --locales en-US",
            )
        }
    }

    @Test
    fun agentsHubOpensScheduledAgentAndBackReturnsToHub() {
        resetAndLaunch()
        runOnMain { viewModel.navigate(AppRoute.Agents) }
        waitForTag("settings_agents_screen")
        composeRule.onNodeWithTag("agent_row_scheduled").assertIsDisplayed()
        composeRule.onNodeWithTag("agent_row_scheduled").performClick()
        waitForTag("scheduled_agent_screen")
        composeRule.onNodeWithTag("scheduled_agent_model_route").assertIsDisplayed()
        composeRule.onNodeWithTag("scheduled_agent_general_prompt_toggle").assertExists()
        composeRule.onNodeWithTag("scheduled_agent_memory_prompt_toggle").assertExists()
        composeRule.onNodeWithTag("top_bar_back").performClick()
        waitForTag("settings_agents_screen")
        composeRule.onNodeWithTag("agent_row_scheduled").assertIsDisplayed()
    }

    @Test
    fun scheduledAgentPromptsAndToolsReflectFrozenContract() {
        resetAndLaunch()
        runOnMain { viewModel.navigate(AppRoute.ScheduledAgent) }
        waitForTag("scheduled_agent_screen")
        val context = InstrumentationRegistry.getInstrumentation().targetContext

        composeRule.onNodeWithTag("scheduled_agent_general_prompt_toggle")
            .performScrollTo()
            .performClick()
        waitForTag("scheduled_agent_general_prompt_text")
        composeRule.onNodeWithTag("scheduled_agent_general_prompt_text")
            .assertTextEquals(SCHEDULED_AGENT_SYSTEM_PROMPT)

        composeRule.onNodeWithTag("scheduled_agent_general_tools_toggle")
            .performScrollTo()
            .performClick()
        waitForTag("scheduled_agent_general_tools_list")
        composeRule.onNodeWithTag("scheduled_agent_general_tools_count", useUnmergedTree = true)
            .assertTextEquals(context.getString(R.string.agent_tools_count, 4))
        composeRule.onNodeWithTag("scheduled_agent_general_tool_actions_memory", useUnmergedTree = true)
            .performScrollTo()
            .assertTextEquals("read · search")
        composeRule.onNodeWithTag("scheduled_agent_general_tool_actions_project", useUnmergedTree = true)
            .assertTextEquals("list · read · search · grep · glob · git")

        composeRule.onNodeWithTag("scheduled_agent_memory_prompt_toggle")
            .performScrollTo()
            .performClick()
        waitForTag("scheduled_agent_memory_prompt_text")
        composeRule.onNodeWithTag("scheduled_agent_memory_prompt_text")
            .assertTextEquals(MEMORY_CONSOLIDATION_SYSTEM_PROMPT)

        composeRule.onNodeWithTag("scheduled_agent_memory_tools_toggle")
            .performScrollTo()
            .performClick()
        waitForTag("scheduled_agent_memory_tools_list")
        composeRule.onNodeWithTag("scheduled_agent_memory_tools_count", useUnmergedTree = true)
            .assertTextEquals(context.getString(R.string.agent_tools_count, 1))
        composeRule.onNodeWithTag("scheduled_agent_memory_tool_actions_memory", useUnmergedTree = true)
            .performScrollTo()
            .assertTextEquals("list · search · merge · write · forget")
    }

    @Test
    fun modelPickerUpdatesScheduledModelAndEffortOnly() {
        resetAndLaunch()
        runOnMain { viewModel.navigate(AppRoute.ScheduledAgent) }
        waitForTag("scheduled_agent_screen")
        val initialChatModel = viewModel.uiState.value.agentSettings.model.key
        composeRule.onNodeWithText("DeepSeek V4.1 Flash").assertIsDisplayed()

        composeRule.onNodeWithTag("scheduled_agent_model_route").performClick()
        waitForTag("agent_model_picker_screen")
        composeRule.onNodeWithTag("agent_model_k3.2-flash")
            .performScrollTo()
            .performClick()
        CollabTestSupport.waitFor("scheduled model saved") {
            val config = viewModel.uiState.value.scheduledAgentModel
            config.providerId == ProviderCatalog.KIMI_CODE &&
                config.modelId == ProviderCatalog.KIMI_FLASH_MODEL
        }
        composeRule.waitForIdle()
        composeRule.onNodeWithTag("top_bar_back").performClick()
        waitForTag("scheduled_agent_screen")
        composeRule.onNodeWithText("Kimi K3.2 Flash").assertIsDisplayed()
        composeRule.onNodeWithText("Kimi Code · 1M context").assertIsDisplayed()
        assertEquals(
            ScheduledAgentModelConfig(
                ProviderCatalog.KIMI_CODE,
                ProviderCatalog.KIMI_FLASH_MODEL,
                "high",
            ),
            runBlocking { app.container.stores!!.settings.getScheduledAgentModel() },
        )
        assertEquals(initialChatModel, viewModel.uiState.value.agentSettings.model.key)

        composeRule.onNodeWithTag("scheduled_agent_effort_max")
            .performScrollTo()
            .performClick()
        CollabTestSupport.waitFor("scheduled effort saved") {
            viewModel.uiState.value.scheduledAgentModel.effort == "max"
        }
        CollabTestSupport.waitFor("scheduled effort persisted") {
            runBlocking { app.container.stores!!.settings.getScheduledAgentModel().effort == "max" }
        }
        assertEquals(
            ScheduledAgentModelConfig(
                ProviderCatalog.KIMI_CODE,
                ProviderCatalog.KIMI_FLASH_MODEL,
                "max",
            ),
            runBlocking { app.container.stores!!.settings.getScheduledAgentModel() },
        )
    }

    @Test
    fun captureScheduledAgentScreens() {
        CollabTestSupport.setNightMode("no")
        CollabTestSupport.shell("settings put system font_scale 1.0")
        setLocale("en-US")
        resetAndLaunch()

        runOnMain { viewModel.navigate(AppRoute.Agents) }
        waitForTag("settings_agents_screen")
        waitForTag("agent_row_director")
        waitForTag("agent_row_children")
        waitForTag("agent_row_scheduled")
        val hubDirector = bounds("agent_row_director")
        val hubChildren = bounds("agent_row_children")
        val hubScheduled = bounds("agent_row_scheduled")
        assertEquals("hub cards share height", hubDirector.height, hubChildren.height, 1f)
        assertEquals("hub cards share height", hubChildren.height, hubScheduled.height, 1f)
        assertEquals("hub cards share width", hubDirector.width, hubChildren.width, 1f)
        assertEquals("hub cards share width", hubChildren.width, hubScheduled.width, 1f)
        capture("hub_3_agents")

        composeRule.onNodeWithTag("agent_row_scheduled").performClick()
        waitForTag("scheduled_agent_screen")
        waitForTag("scheduled_agent_model_route")
        composeRule.onNodeWithTag("scheduled_agent_model_route").assertIsDisplayed()
        composeRule.onNodeWithTag("scheduled_agent_effort_low").assertIsDisplayed()
        composeRule.onNodeWithTag("scheduled_agent_effort_high").assertIsDisplayed()
        capture("scheduled_agent_detail")

        composeRule.onNodeWithTag("scheduled_agent_memory_tools_toggle")
            .performScrollTo()
            .performClick()
        waitForTag("scheduled_agent_memory_tools_list")
        composeRule.onNodeWithTag("scheduled_agent_memory_tool_actions_memory")
            .performScrollTo()
            .assertTextEquals("list · search · merge · write · forget")
        capture("scheduled_agent_memory_tools")
    }

    @Test
    fun captureChineseScheduledAgentAndBuiltinScheduleScreens() {
        CollabTestSupport.setNightMode("no")
        CollabTestSupport.shell("settings put system font_scale 1.0")
        setLocale("zh-CN")
        resetAndLaunch()

        runOnMain { viewModel.navigate(AppRoute.Agents) }
        waitForTag("settings_agents_screen")
        waitForTag("agent_row_director")
        waitForTag("agent_row_children")
        waitForTag("agent_row_scheduled")
        val zhDirector = bounds("agent_row_director")
        val zhChildren = bounds("agent_row_children")
        val zhScheduled = bounds("agent_row_scheduled")
        assertEquals("zh hub cards share height", zhDirector.height, zhChildren.height, 1f)
        assertEquals("zh hub cards share height", zhChildren.height, zhScheduled.height, 1f)
        assertEquals("zh hub cards share width", zhDirector.width, zhChildren.width, 1f)
        assertEquals("zh hub cards share width", zhChildren.width, zhScheduled.width, 1f)
        composeRule.onNodeWithText("定时任务").assertIsDisplayed()
        capture("hub_3_agents_zh")

        val builtinId = ScheduleStore.BUILTIN_CONSOLIDATE_ID
        CollabTestSupport.waitFor("builtin schedule loaded") {
            viewModel.uiState.value.schedules.any { it.id == builtinId && it.builtin }
        }
        runOnMain { viewModel.navigate(AppRoute.Tasks) }
        waitForTag("tasks_screen")
        composeRule.onNodeWithTag("tasks_mode_schedules").performClick()
        waitForTag("schedules_section")
        waitForTag("tasks_list")
        composeRule.onNodeWithTag("tasks_list")
            .performScrollToNode(hasTestTag("schedule_row_$builtinId"))
        waitForTag("schedule_row_$builtinId")
        composeRule.onNodeWithTag("schedule_row_$builtinId").assertIsDisplayed()
        composeRule.onNodeWithText("整理记忆").assertIsDisplayed()
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val expected = context.getString(R.string.schedule_builtin_consolidate_desc)
        assertTrue("expected Chinese builtin description, got: $expected", expected.contains("自动合并"))
        assertFalse(expected.contains("Run the scheduled memory consolidation"))
        composeRule.onNodeWithTag("schedule_prompt_$builtinId")
            .assertIsDisplayed()
            .assertTextEquals(expected)
        capture("schedule_builtin_card")
    }

    private fun resetAndLaunch() {
        assertTrue(
            runBlocking { app.container.resetForTests(FakeUiNodeGateway(), FakeUiKimiGateway()) },
        )
        val launched = ActivityScenario.launch(MainActivity::class.java)
        scenario = launched
        launched.onActivity { activity ->
            activity.window.clearFlags(WindowManager.LayoutParams.FLAG_SECURE)
            viewModel = ViewModelProvider(activity)[CollabViewModel::class.java]
        }
        CollabTestSupport.waitFor("ui loaded") { !viewModel.uiState.value.loading }
        CollabTestSupport.waitFor("scheduled model loaded") {
            viewModel.uiState.value.scheduledAgentModel == ScheduledAgentModelConfig.DEFAULT
        }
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

    private fun bounds(tag: String): Rect =
        composeRule.onNodeWithTag(tag, useUnmergedTree = true).fetchSemanticsNode().boundsInRoot

    private fun setLocale(tag: String) {
        val locale = if (tag == "zh-CN") "zh-CN" else "en-US"
        CollabTestSupport.shell("cmd locale set-app-locales ${CollabTestSupport.PACKAGE_NAME} --locales $locale")
        CollabTestSupport.waitFor("app locale $locale") {
            CollabTestSupport.shell(
                "cmd locale get-app-locales ${CollabTestSupport.PACKAGE_NAME}",
            ).contains(locale)
        }
        SystemClock.sleep(500)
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
        // App-specific external dirs are removed when Gradle uninstalls the APK; keep a shared copy.
        CollabTestSupport.shell("mkdir -p /sdcard/Pictures/collab-screenshots-v3")
        CollabTestSupport.shell("screencap -p /sdcard/Pictures/collab-screenshots-v3/$name.png")
        val dirs = listOfNotNull(
            context.getExternalFilesDir(null)?.let { File(it, "screenshots") },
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
