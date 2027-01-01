package app.collab

import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.assertTextEquals
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.junit4.createEmptyComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onAllNodesWithText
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
import app.collab.model.ProjectInfo
import app.collab.model.WorkerCounts
import app.collab.model.WorkerSummary
import app.collab.model.WorkerUsage
import app.collab.schedule.ScheduleEntry
import app.collab.schedule.ScheduleStatusKind
import app.collab.schedule.cadenceShortLabel
import app.collab.schedule.scheduleStatusLabel
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class UiOverhaulUiTest {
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
    fun tasksModePillSwitchesListsAndSurvivesRecreation() {
        val worker = WorkerSummary(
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
        val gateway = FakeUiNodeGateway().apply {
            projects = listOf(ProjectInfo(id = "proj", name = "Collab App", root = "/work", activeWorkers = 1))
            agents = fakeNodeAgents()
            workers = listOf(worker)
        }
        assertTrue(runBlocking { app.container.resetForTests(gateway, FakeUiKimiGateway()) })
        runBlocking {
            app.container.stores!!.cache.savePaired(CollabTestSupport.pairedNode())
            app.container.stores!!.schedules.add(
                ScheduleEntry(
                    name = "Daily audit",
                    prompt = "Audit the repo",
                    kind = ScheduleEntry.KIND_DAILY,
                    localTime = "09:30",
                ),
            )
        }
        launchAndWait { it.workers.any { w -> w.id == "w1" } && it.schedules.size >= 2 }
        runOnMain { viewModel.navigate(AppRoute.Tasks) }
        waitForTag("tasks_screen")
        val context = InstrumentationRegistry.getInstrumentation().targetContext

        waitForTag("tasks_mode_pill")
        composeRule.onNodeWithTag("tasks_mode_tasks").assertIsSelected()
        composeRule.onNodeWithText(context.getString(R.string.tasks_current_section_title))
            .assertIsDisplayed()
        assertTrue(
            "schedules stay off the 任务 segment",
            composeRule.onAllNodesWithTag("schedules_section").fetchSemanticsNodes().isEmpty() &&
                composeRule.onAllNodesWithTag("schedule_row_x").fetchSemanticsNodes().isEmpty(),
        )

        composeRule.onNodeWithTag("tasks_mode_schedules").performClick()
        waitForTag("schedules_section")
        composeRule.onNodeWithTag("tasks_mode_schedules").assertIsSelected()
        composeRule.onNodeWithText(context.getString(R.string.schedule_card_section_upcoming))
            .assertIsDisplayed()
        composeRule.onNodeWithText("Daily audit").assertIsDisplayed()
        assertTrue(
            "workers stay off the 定时 segment",
            composeRule.onAllNodesWithTag("worker_card_w1").fetchSemanticsNodes().isEmpty(),
        )

        scenario!!.recreate()
        attachViewModel()
        waitForTag("tasks_screen")
        composeRule.onNodeWithTag("tasks_mode_schedules").assertIsSelected()
        waitForTag("schedules_section")
    }

    @Test
    fun scheduleCardShowsPromptAndHasNoReadOnlyControls() {
        assertTrue(runBlocking { app.container.resetForTests(FakeUiNodeGateway(), FakeUiKimiGateway()) })
        val longPrompt = "Check workers and report status. Look for stalled turns, failed " +
            "retries, and anything that needs attention before the next run."
        val ids = runBlocking {
            val store = app.container.stores!!.schedules
            val custom = store.add(
                ScheduleEntry(
                    name = "Hourly check",
                    prompt = longPrompt,
                    kind = ScheduleEntry.KIND_INTERVAL,
                    everyMinutes = 60,
                ),
            )
            store.setEnabled(custom.id, false)
            store.ensureBuiltin()
            custom.id to ScheduleStore.BUILTIN_CONSOLIDATE_ID
        }
        launchAndWait { it.schedules.size >= 2 }
        runOnMain { viewModel.navigate(AppRoute.Tasks) }
        waitForTag("tasks_screen")
        composeRule.onNodeWithTag("tasks_mode_schedules").performClick()
        waitForTag("schedules_section")
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val isChinese = context.resources.configuration.locales[0].language.lowercase().startsWith("zh")
        composeRule.onNodeWithTag("schedule_row_${ids.first}").performScrollTo()
        composeRule.onNodeWithText("Hourly check").assertIsDisplayed()
        composeRule.onNodeWithTag("schedule_prompt_${ids.first}").assertIsDisplayed()
        composeRule.onNodeWithText(longPrompt).assertIsDisplayed()
        composeRule.onNodeWithTag("schedule_prompt_toggle_${ids.first}")
            .assertTextEquals(context.getString(R.string.schedule_prompt_expand))
            .performClick()
        composeRule.onNodeWithTag("schedule_prompt_toggle_${ids.first}")
            .assertTextEquals(context.getString(R.string.schedule_prompt_collapse))
        composeRule.onNodeWithTag("schedule_last_status_${ids.first}")
            .assertTextEquals(scheduleStatusLabel(ScheduleStatusKind.PAUSED, isChinese))
            .assertIsDisplayed()
        composeRule.onNodeWithText(
            cadenceShortLabel(
                ScheduleEntry(kind = ScheduleEntry.KIND_INTERVAL, everyMinutes = 60),
                isChinese,
            ),
        ).assertIsDisplayed()

        val forbidden = listOf(
            "schedule_switch_${ids.first}",
            "schedule_time_edit_${ids.first}",
            "schedule_delete_${ids.first}",
            "schedule_switch_${ids.second}",
            "schedule_time_edit_${ids.second}",
            "schedule_delete_${ids.second}",
            "schedule_time_dialog",
        )
        assertTrue(
            "schedule cards must be view-only: $forbidden",
            forbidden.all { tag -> composeRule.onAllNodesWithTag(tag).fetchSemanticsNodes().isEmpty() },
        )
    }

    @Test
    fun scheduleCardShowsLastRunReportAndExpands() {
        val report = buildString {
            appendLine("Last run found three stale branches that still point at merged work.")
            repeat(6) { index ->
                appendLine(
                    "Detail line ${index + 1}: branch audit finished with no conflicts " +
                        "and the workspace stayed clean throughout the check.",
                )
            }
            append("Final line of the report.")
        }.trim()
        assertTrue("report fixture must exceed the 260-char clamp", report.length > 260)
        assertTrue(runBlocking { app.container.resetForTests(FakeUiNodeGateway(), FakeUiKimiGateway()) })
        val id = runBlocking {
            app.container.stores!!.schedules.add(
                ScheduleEntry(
                    name = "Nightly audit",
                    prompt = "Audit branches",
                    kind = ScheduleEntry.KIND_DAILY,
                    localTime = "09:30",
                    lastRunAt = 1_700_000_000_000L,
                    lastStatus = ScheduleEntry.STATUS_ERROR,
                    lastReport = report,
                ),
            ).id
        }
        launchAndWait { it.schedules.any { s -> s.id == id && s.lastReport == report } }
        runOnMain { viewModel.navigate(AppRoute.Tasks) }
        waitForTag("tasks_screen")
        composeRule.onNodeWithTag("tasks_mode_schedules").performClick()
        waitForTag("schedules_section")
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val isChinese = context.resources.configuration.locales[0].language.lowercase().startsWith("zh")
        composeRule.onNodeWithTag("schedule_row_$id").performScrollTo()
        composeRule.onNodeWithTag("schedule_row_$id").assertIsDisplayed()
        composeRule.onNodeWithText(context.getString(R.string.schedule_card_latest_error))
            .assertIsDisplayed()
        composeRule.onNodeWithTag("schedule_last_status_$id")
            .assertTextEquals(scheduleStatusLabel(ScheduleStatusKind.ATTENTION, isChinese))
            .assertIsDisplayed()
        composeRule.onNodeWithTag("schedule_last_report_$id").assertIsDisplayed()
        composeRule.onNodeWithText(report).assertIsDisplayed()
        composeRule.onNodeWithTag("schedule_last_report_toggle_$id")
            .assertTextEquals(context.getString(R.string.schedule_prompt_expand))
            .performClick()
        composeRule.onNodeWithTag("schedule_last_report_toggle_$id")
            .assertTextEquals(context.getString(R.string.schedule_prompt_collapse))
    }

    @Test
    fun workerCardShowsTaskTitlePrimaryAndProfileMetaSecondary() {
        val worker = WorkerSummary(
            id = "w1",
            name = "Small Worker",
            title = "Add login form validation",
            projectId = "proj",
            projectName = "Collab App",
            profileId = "small",
            profileName = "Small Worker",
            profileRevision = 2,
            modelAlias = "deepseek-v4.1-flash",
            modelName = "DeepSeek V4.1 Flash",
            effort = "low",
            tier = "small",
            status = "running",
            currentActivity = "Editing files",
            createdAt = 1000,
            updatedAt = 2000,
        )
        val gateway = FakeUiNodeGateway().apply {
            projects = listOf(ProjectInfo(id = "proj", name = "Collab App", root = "/work", activeWorkers = 1))
            agents = fakeNodeAgents()
            workers = listOf(worker)
        }
        assertTrue(runBlocking { app.container.resetForTests(gateway, FakeUiKimiGateway()) })
        runBlocking { app.container.stores!!.cache.savePaired(CollabTestSupport.pairedNode()) }
        launchAndWait { it.workers.any { w -> w.id == "w1" } }
        runOnMain { viewModel.navigate(AppRoute.Tasks) }
        waitForTag("tasks_screen")
        waitForTag("worker_card_w1")
        val titleNode = composeRule.onNodeWithText("Add login form validation", useUnmergedTree = true)
        val metaNode = composeRule.onNodeWithTag("worker_card_meta_w1", useUnmergedTree = true)
        titleNode.assertIsDisplayed()
        metaNode.assertTextEquals("Small Worker · DeepSeek V4.1 Flash").assertIsDisplayed()
        assertTrue(
            "profile name appears in the card",
            composeRule.onAllNodesWithText("Small Worker", substring = true, useUnmergedTree = true)
                .fetchSemanticsNodes().isNotEmpty(),
        )
        assertTrue(
            "task title must render above the profile/meta line",
            titleNode.fetchSemanticsNode().boundsInRoot.top < metaNode.fetchSemanticsNode().boundsInRoot.top,
        )
    }

    @Test
    fun toolsListShowsTaskToolActionsAndParameters() {
        assertTrue(runBlocking { app.container.resetForTests(FakeUiNodeGateway(), FakeUiKimiGateway()) })
        launchAndWait { !it.loading }
        runOnMain { viewModel.navigate(AppRoute.Agent) }
        waitForTag("settings_agent_screen")
        composeRule.onNodeWithTag("agent_tools_toggle").performScrollTo().performClick()
        waitForTag("agent_tools_list")
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        assertTrue(
            "tools count derives from registry",
            composeRule.onAllNodesWithText(context.getString(R.string.agent_tools_count, 7))
                .fetchSemanticsNodes().isNotEmpty(),
        )
        composeRule.onNodeWithTag("agent_tool_task").performScrollTo().assertIsDisplayed()
        composeRule.onNodeWithTag("agent_tool_actions_task")
            .performScrollTo()
            .assertTextEquals("start · list · status · steer · cancel · wait")
        composeRule.onNodeWithTag("agent_tool_param_task_name")
            .performScrollTo()
            .assertIsDisplayed()
        composeRule.onNodeWithTag("agent_tool_param_task_projectId")
            .performScrollTo()
            .assertIsDisplayed()
        composeRule.onNodeWithTag("agent_tool_param_task_brief")
            .performScrollTo()
            .assertIsDisplayed()
        composeRule.onNodeWithTag("agent_tool_param_task_tier")
            .performScrollTo()
            .assertIsDisplayed()
        composeRule.onNodeWithTag("agent_tool_param_task_taskIds")
            .performScrollTo()
            .assertIsDisplayed()
        composeRule.onNodeWithTag("agent_tool_param_task_timeoutSeconds")
            .performScrollTo()
            .assertIsDisplayed()
    }

    @Test
    fun memoryScreenRendersEntriesAndDeletesUntilEmpty() {
        assertTrue(runBlocking { app.container.resetForTests(FakeUiNodeGateway(), FakeUiKimiGateway()) })
        runBlocking {
            val stores = app.container.stores!!
            stores.cache.savePaired(CollabTestSupport.pairedNode())
            stores.memory.write("coding-style", "short answers", null)
            stores.memory.write("billing", "uses cents", "proj-a")
        }
        launchAndWait { it.memory.global.isNotEmpty() && it.memory.projects.isNotEmpty() }
        runOnMain { viewModel.navigate(AppRoute.Settings) }
        waitForTag("settings_screen")
        composeRule.onNodeWithTag("settings_memory").performClick()
        waitForTag("memory_screen")
        waitForTag("memory_entry_global_coding-style")
        composeRule.onNodeWithTag("memory_entry_global_coding-style").assertIsDisplayed()
        composeRule.onNodeWithTag("memory_entry_proj-a_billing").performScrollTo().assertIsDisplayed()
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        assertTrue(
            composeRule.onAllNodesWithText(context.getString(R.string.memory_importance, 3))
                .fetchSemanticsNodes().isNotEmpty(),
        )

        composeRule.onNodeWithTag("memory_delete_global_coding-style").performClick()
        CollabTestSupport.waitFor("global memory deleted") {
            runBlocking { app.container.stores!!.memory.snapshot().global.isEmpty() }
        }
        composeRule.waitUntil(10_000) {
            composeRule.onAllNodesWithTag("memory_entry_global_coding-style").fetchSemanticsNodes().isEmpty()
        }
        composeRule.onNodeWithTag("memory_delete_proj-a_billing").performScrollTo().performClick()
        CollabTestSupport.waitFor("project memory deleted") {
            runBlocking { app.container.stores!!.memory.snapshot().projects.isEmpty() }
        }
        waitForTag("memory_empty")
        composeRule.onNodeWithText(context.getString(R.string.memory_empty)).assertIsDisplayed()
    }

    private fun launchAndWait(predicate: (CollabUiState) -> Boolean) {
        val launched = ActivityScenario.launch(MainActivity::class.java)
        scenario = launched
        launched.onActivity { activity ->
            activity.window.clearFlags(android.view.WindowManager.LayoutParams.FLAG_SECURE)
            viewModel = ViewModelProvider(activity)[CollabViewModel::class.java]
        }
        CollabTestSupport.waitFor("ui loaded") { !viewModel.uiState.value.loading }
        CollabTestSupport.waitFor("state ready") { predicate(viewModel.uiState.value) }
        composeRule.waitForIdle()
    }

    private fun attachViewModel() {
        scenario?.onActivity { activity ->
            activity.window.clearFlags(android.view.WindowManager.LayoutParams.FLAG_SECURE)
            viewModel = ViewModelProvider(activity)[CollabViewModel::class.java]
        }
    }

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
