package app.collab

import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.junit4.createEmptyComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performScrollToNode
import androidx.compose.ui.test.performTextInput
import androidx.lifecycle.ViewModelProvider
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import app.collab.model.ModelCompletion
import app.collab.model.ModelDelta
import app.collab.model.ModelToolCall
import app.collab.model.ProjectInfo
import app.collab.model.ToolSpec
import app.collab.net.DirectorGateway
import app.collab.schedule.ScheduleEntry
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonArray
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class DirectorEnhancementsUiTest {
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
    fun composerStopButtonStopsActiveTriggerAndKeepsPartialText() {
        val kimi = BlockingUiKimiGateway("Partial streamed")
        assertTrue(runBlocking { app.container.resetForTests(FakeUiNodeGateway(), kimi) })
        runBlocking { app.container.stores!!.settings.saveApiKey("test-key") }
        launch()
        waitForKeyPresent()

        composeRule.onNodeWithTag("composer_input").performTextInput("Write a long answer")
        composeRule.waitForIdle()
        composeRule.onNodeWithTag("composer_action_button").performClick()
        waitForTag("composer_stop_button")
        CollabTestSupport.waitFor("partial stream visible") {
            viewModel.uiState.value.streamingText == "Partial streamed"
        }
        composeRule.waitForIdle()
        composeRule.onNodeWithTag("composer_stop_button").assertIsDisplayed().performClick()
        CollabTestSupport.waitFor("director stopped") {
            !viewModel.uiState.value.directorActive && viewModel.uiState.value.pendingTriggersZero()
        }
        waitForTagGone("composer_stop_button")
        val stopped = viewModel.uiState.value.timeline.firstOrNull { it.status == "stopped" }
        assertEquals("Partial streamed", stopped?.content)
        assertTrue(
            "stopped row is persisted with partial text",
            runBlocking { app.container.stores!!.chat.timeline().any { it.status == "stopped" && it.content == "Partial streamed" } },
        )
    }

    @Test
    fun approvalDialogBlocksTaskUntilConfirmed() {
        val gateway = FakeUiNodeGateway().apply {
            projects = listOf(ProjectInfo("proj", "Collab App", "/work", 0))
            agents = fakeNodeAgents()
        }
        val kimi = FakeUiKimiGateway().apply {
            enqueue(taskCompletion("call_task"))
            enqueue(textCompletion("Delegated safely"))
        }
        assertTrue(runBlocking { app.container.resetForTests(gateway, kimi) })
        runBlocking {
            val stores = app.container.stores!!
            stores.cache.savePaired(CollabTestSupport.pairedNode())
            stores.settings.saveApiKey("test-key")
        }
        launch()
        waitForKeyPresent()

        composeRule.onNodeWithTag("composer_input").performTextInput("Delegate the work")
        composeRule.waitForIdle()
        composeRule.onNodeWithTag("composer_action_button").performClick()
        CollabTestSupport.waitFor("approval pending in state") {
            viewModel.uiState.value.pendingApproval != null
        }
        waitForTag("approval_dialog")
        composeRule.waitForIdle()
        composeRule.onNodeWithText("Project: proj").assertExists()
        composeRule.onNodeWithText("Brief: UI approval task").assertExists()
        composeRule.onNodeWithTag("approval_confirm").assertIsDisplayed()
        assertTrue("worker must not be created before confirm", gateway.createWorkerRequests.isEmpty())
        composeRule.onNodeWithTag("approval_confirm").performClick()
        waitForTagGone("approval_dialog")
        CollabTestSupport.waitFor("worker created after approval") { gateway.createWorkerRequests.size == 1 }
        CollabTestSupport.waitFor("assistant answered after approval") {
            viewModel.uiState.value.timeline.any { it.content == "Delegated safely" }
        }
        assertEquals("proj", gateway.createWorkerRequests.single().projectId)
    }

    @Test
    fun tasksScreenListsTogglesAndDeletesSchedules() {
        assertTrue(runBlocking { app.container.resetForTests(FakeUiNodeGateway(), FakeUiKimiGateway()) })
        val ids = runBlocking {
            val schedules = app.container.stores!!.schedules
            val daily = schedules.add(
                ScheduleEntry(
                    name = "Morning audit",
                    prompt = "Audit the repo",
                    kind = ScheduleEntry.KIND_DAILY,
                    localTime = "09:30",
                ),
            )
            val hourly = schedules.add(
                ScheduleEntry(
                    name = "Hourly check",
                    prompt = "Check workers",
                    kind = ScheduleEntry.KIND_INTERVAL,
                    everyMinutes = 60,
                ),
            )
            daily.id to hourly.id
        }
        launch()
        CollabTestSupport.waitFor("schedules loaded") {
            viewModel.uiState.value.schedules.size == 2
        }
        composeRule.onNodeWithTag("composer_functions_button").performClick()
        waitForTag("function_sheet")
        composeRule.onNodeWithTag("function_item_tasks").performClick()
        waitForTag("tasks_screen")
        composeRule.onNodeWithTag("tasks_list").performScrollToNode(hasTestTag("schedule_row_${ids.first}"))
        composeRule.onNodeWithTag("schedules_section").assertIsDisplayed()
        composeRule.onNodeWithTag("schedule_row_${ids.first}").assertIsDisplayed()
        composeRule.onNodeWithText("Morning audit").assertIsDisplayed()
        composeRule.onNodeWithText("Hourly check").assertIsDisplayed()

        composeRule.onNodeWithTag("schedule_switch_${ids.first}").performClick()
        CollabTestSupport.waitFor("schedule disabled") {
            runBlocking { app.container.stores!!.schedules.get(ids.first)?.enabled == false }
        }
        composeRule.onNodeWithTag("schedule_delete_${ids.second}").performClick()
        CollabTestSupport.waitFor("schedule deleted") {
            runBlocking { app.container.stores!!.schedules.get(ids.second) == null }
        }
        composeRule.waitUntil(10_000) {
            composeRule.onAllNodesWithTag("schedule_row_${ids.second}").fetchSemanticsNodes().isEmpty()
        }
        composeRule.onNodeWithTag("schedule_row_${ids.first}").assertIsDisplayed()
    }

    @Test
    fun agentSettingsShowsAutoApproveBudgetAndMemorySection() {
        assertTrue(runBlocking { app.container.resetForTests(FakeUiNodeGateway(), FakeUiKimiGateway()) })
        runBlocking {
            val stores = app.container.stores!!
            stores.cache.savePaired(CollabTestSupport.pairedNode())
            stores.memory.write("coding-style", "short answers", null)
            stores.memory.write("billing", "uses cents", "proj-a")
        }
        launch()
        CollabTestSupport.waitFor("memory and prefs loaded") {
            val state = viewModel.uiState.value
            state.memory.global.isNotEmpty() && state.memory.projects.isNotEmpty()
        }
        composeRule.onNodeWithTag("composer_functions_button").performClick()
        waitForTag("function_sheet")
        composeRule.onNodeWithTag("function_item_settings").performClick()
        waitForTag("settings_screen")
        composeRule.onNodeWithTag("settings_agent").performClick()
        waitForTag("settings_agents_screen")
        composeRule.onNodeWithTag("agent_row_director").performClick()
        waitForTag("settings_agent_screen")

        composeRule.onNodeWithTag("agent_auto_approve_switch", useUnmergedTree = true)
            .performScrollTo()
            .performClick()
        CollabTestSupport.waitFor("auto approve persisted") {
            runBlocking { app.container.stores!!.settings.isAutoApprove() }
        }
        composeRule.onNodeWithTag("agent_token_budget_text").performScrollTo().assertIsDisplayed()

        composeRule.onNodeWithTag("director_memory_section").performScrollTo()
        composeRule.onNodeWithTag("memory_entry_global_coding-style").performScrollTo().assertIsDisplayed()
        composeRule.onNodeWithTag("memory_entry_proj-a_billing").performScrollTo().assertIsDisplayed()
        composeRule.onNodeWithTag("memory_delete_global_coding-style").performScrollTo().performClick()
        CollabTestSupport.waitFor("memory entry deleted") {
            runBlocking { app.container.stores!!.memory.snapshot().global.isEmpty() }
        }
        composeRule.waitUntil(10_000) {
            composeRule.onAllNodesWithTag("memory_entry_global_coding-style").fetchSemanticsNodes().isEmpty()
        }
        composeRule.onNodeWithTag("memory_entry_proj-a_billing").assertIsDisplayed()
    }

    private fun CollabUiState.pendingTriggersZero(): Boolean =
        timeline.none { it.activePhase != null }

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

    private fun taskCompletion(callId: String) = ModelCompletion(
        content = null,
        reasoning = "Delegate",
        toolCalls = listOf(
            ModelToolCall(
                id = callId,
                name = "task",
                arguments = """{"projectId":"proj","tier":"small","brief":"UI approval task"}""",
            ),
        ),
        usage = null,
        finishReason = "tool_calls",
    )

    private fun textCompletion(text: String) = ModelCompletion(
        content = text,
        reasoning = null,
        toolCalls = emptyList(),
        usage = null,
        finishReason = "stop",
    )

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
}

/** Emits a partial delta then suspends until cancelled, keeping the Director trigger active. */
class BlockingUiKimiGateway(private val partial: String) : DirectorGateway {
    val started = CompletableDeferred<Unit>()

    override suspend fun streamChat(
        providerId: String,
        modelId: String,
        apiKey: String,
        sessionId: String,
        messages: JsonArray,
        tools: List<ToolSpec>,
        reasoningEffort: String,
        onDelta: (ModelDelta) -> Unit,
    ): ModelCompletion {
        onDelta(ModelDelta(content = partial))
        started.complete(Unit)
        CompletableDeferred<Unit>().await()
        return ModelCompletion(partial, null, emptyList(), null, "stop")
    }

    override suspend fun webSearch(
        providerId: String,
        apiKey: String,
        query: String,
        count: Int,
        needContent: Boolean,
    ): String = """{"search_results":[]}"""

    override suspend fun fetch(providerId: String, apiKey: String, url: String): String = """{"content":""}"""

    override suspend fun testApiKey(providerId: String, apiKey: String, sessionId: String) = Unit
}
