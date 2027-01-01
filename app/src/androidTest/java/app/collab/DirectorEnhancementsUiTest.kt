package app.collab

import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.junit4.createEmptyComposeRule
import androidx.compose.ui.test.longClick
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performScrollToNode
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.performTextReplacement
import androidx.compose.ui.test.performTouchInput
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
        val sendBounds = composeRule.onNodeWithTag("composer_action_button").fetchSemanticsNode().boundsInRoot
        val sendComposerTop = composeRule.onNodeWithTag("composer_bar").fetchSemanticsNode().boundsInRoot.top
        composeRule.onNodeWithTag("composer_action_button").performClick()
        waitForTag("composer_stop_button")
        val stopNode = composeRule.onNodeWithTag("composer_stop_button").fetchSemanticsNode()
        val stopBounds = stopNode.boundsInRoot
        val stopComposerTop = composeRule.onNodeWithTag("composer_bar").fetchSemanticsNode().boundsInRoot.top
        assertTrue(
            "stop morphs in the same slot: send=$sendBounds stop=$stopBounds " +
                "sendRel=${sendBounds.top - sendComposerTop} stopRel=${stopBounds.top - stopComposerTop}",
            kotlin.math.abs(stopBounds.left - sendBounds.left) <= 1f &&
                kotlin.math.abs(stopBounds.width - sendBounds.width) <= 1f &&
                kotlin.math.abs(stopBounds.height - sendBounds.height) <= 1f &&
                kotlin.math.abs(
                    (stopBounds.top - stopComposerTop) - (sendBounds.top - sendComposerTop),
                ) <= 1.5f,
        )
        val stopDescription = stopNode.config[SemanticsProperties.ContentDescription].joinToString(", ")
        assertTrue(
            "stop description toggles: $stopDescription",
            stopDescription.startsWith("Stop the current reply"),
        )
        assertTrue(
            "one FAB only", composeRule.onAllNodesWithTag("composer_action_button").fetchSemanticsNodes().isEmpty(),
        )
        assertEquals(48f, stopNode.boundsInRoot.height / composeRule.density.density, 1f)
        CollabTestSupport.waitFor("partial stream visible") {
            viewModel.uiState.value.streamingText == "Partial streamed"
        }
        composeRule.waitForIdle()
        composeRule.onNodeWithTag("composer_stop_button").assertIsDisplayed().performClick()
        CollabTestSupport.waitFor("director stopped") {
            !viewModel.uiState.value.directorActive && viewModel.uiState.value.pendingTriggersZero()
        }
        waitForTag("composer_action_button")
        assertTrue(composeRule.onAllNodesWithTag("composer_stop_button").fetchSemanticsNodes().isEmpty())
        val revertDescription = composeRule.onNodeWithTag("composer_action_button")
            .fetchSemanticsNode().config[SemanticsProperties.ContentDescription].joinToString(", ")
        assertTrue(
            "send description restored: $revertDescription",
            revertDescription.startsWith("Send message"),
        )
        val stopped = viewModel.uiState.value.timeline.firstOrNull { it.status == "stopped" }
        assertEquals("Partial streamed", stopped?.content)
        assertTrue(
            "stopped row is persisted with partial text",
            runBlocking { app.container.stores!!.chat.timeline().any { it.status == "stopped" && it.content == "Partial streamed" } },
        )
    }

    @Test
    fun composerActionMorphsBetweenSendAndStop() {
        val kimi = BlockingUiKimiGateway("Streaming body")
        assertTrue(runBlocking { app.container.resetForTests(FakeUiNodeGateway(), kimi) })
        runBlocking { app.container.stores!!.settings.saveApiKey("test-key") }
        launch()
        waitForKeyPresent()

        composeRule.onNodeWithTag("composer_action_button").assertIsDisplayed()
        assertTrue(composeRule.onAllNodesWithTag("composer_stop_button").fetchSemanticsNodes().isEmpty())

        composeRule.onNodeWithTag("composer_input").performTextInput("Start streaming")
        composeRule.waitForIdle()
        composeRule.onNodeWithTag("composer_action_button").performClick()
        CollabTestSupport.waitFor("stream active") {
            viewModel.uiState.value.directorActive && viewModel.uiState.value.draft.isBlank()
        }
        waitForTag("composer_stop_button")

        // Long press still opens the context breakdown while the FAB shows Stop.
        composeRule.onNodeWithTag("composer_stop_button").performTouchInput { longClick() }
        waitForTag("context_detail_panel")
        composeRule.onNodeWithTag("context_detail_scrim").performClick()
        waitForTagGone("context_detail_panel")

        // Typing flips the slot back to Send (send replaces the running turn).
        composeRule.onNodeWithTag("composer_input").performTextInput("replace it")
        composeRule.waitForIdle()
        waitForTag("composer_action_button")
        assertTrue(composeRule.onAllNodesWithTag("composer_stop_button").fetchSemanticsNodes().isEmpty())
        composeRule.onNodeWithTag("composer_action_button").performTouchInput { longClick() }
        waitForTag("context_detail_panel")
        composeRule.onNodeWithTag("context_detail_scrim").performClick()
        waitForTagGone("context_detail_panel")

        // Clearing the draft while streaming returns to Stop; a tap stops without sending.
        composeRule.onNodeWithTag("composer_input").performTextReplacement("")
        composeRule.waitForIdle()
        waitForTag("composer_stop_button")
        composeRule.onNodeWithTag("composer_stop_button").performClick()
        CollabTestSupport.waitFor("stopped") {
            !viewModel.uiState.value.directorActive && viewModel.uiState.value.pendingTriggersZero()
        }
        waitForTag("composer_action_button")
    }

    @Test
    fun tasksScreenSplitsWorkersAndSchedulesIntoReadOnlyTabs() {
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
            viewModel.uiState.value.schedules.size == 3
        }
        composeRule.onNodeWithTag("composer_functions_button").performClick()
        waitForTag("function_sheet")
        composeRule.onNodeWithTag("function_item_tasks").performClick()
        waitForTag("tasks_screen")

        // Default mode is 任务: schedules are not mixed into the worker list.
        waitForTag("tasks_empty")
        composeRule.onNodeWithTag("tasks_mode_tasks").assertIsSelected()
        assertTrue(
            "worker mode must not render schedule cards",
            composeRule.onAllNodesWithTag("schedule_row_${ids.first}").fetchSemanticsNodes().isEmpty() &&
                composeRule.onAllNodesWithTag("schedules_section").fetchSemanticsNodes().isEmpty(),
        )

        composeRule.onNodeWithTag("tasks_mode_schedules").performClick()
        waitForTag("schedules_section")
        composeRule.onNodeWithTag("tasks_mode_schedules").assertIsSelected()
        composeRule.onNodeWithTag("tasks_list").performScrollToNode(hasTestTag("schedule_row_${ids.first}"))
        composeRule.onNodeWithTag("schedule_row_${ids.first}").assertIsDisplayed()
        composeRule.onNodeWithText("Morning audit").assertIsDisplayed()
        composeRule.onNodeWithTag("schedule_prompt_${ids.first}").assertIsDisplayed()
        composeRule.onNodeWithTag("tasks_list").performScrollToNode(hasTestTag("schedule_row_${ids.second}"))
        composeRule.onNodeWithTag("schedule_row_${ids.second}").assertIsDisplayed()
        composeRule.onNodeWithText("Hourly check").assertIsDisplayed()
        assertTrue(
            "schedule cards must have no toggle/edit/delete controls",
            listOf(
                "schedule_switch_${ids.first}",
                "schedule_time_edit_${ids.first}",
                "schedule_delete_${ids.first}",
                "schedule_switch_${ids.second}",
                "schedule_delete_${ids.second}",
            ).all { tag -> composeRule.onAllNodesWithTag(tag).fetchSemanticsNodes().isEmpty() },
        )

        composeRule.onNodeWithTag("tasks_mode_tasks").performClick()
        waitForTag("tasks_empty")
        assertTrue(
            "switching back to 任务 hides schedule cards",
            composeRule.onAllNodesWithTag("schedule_row_${ids.first}").fetchSemanticsNodes().isEmpty(),
        )
    }

    @Test
    fun memoryScreenListsDeletesAndReplacesAgentSettingsSection() {
        assertTrue(runBlocking { app.container.resetForTests(FakeUiNodeGateway(), FakeUiKimiGateway()) })
        runBlocking {
            val stores = app.container.stores!!
            stores.cache.savePaired(CollabTestSupport.pairedNode())
            stores.memory.write("coding-style", "short answers", null)
            stores.memory.write("billing", "uses cents", "proj-a")
        }
        launch()
        CollabTestSupport.waitFor("memory loaded") {
            val state = viewModel.uiState.value
            state.memory.global.isNotEmpty() && state.memory.projects.isNotEmpty()
        }
        composeRule.onNodeWithTag("composer_functions_button").performClick()
        waitForTag("function_sheet")
        composeRule.onNodeWithTag("function_item_settings").performClick()
        waitForTag("settings_screen")
        waitForTag("settings_memory")
        composeRule.onNodeWithTag("settings_memory").performClick()
        waitForTag("memory_screen")
        waitForTag("memory_entry_global_coding-style")
        composeRule.onNodeWithTag("memory_entry_global_coding-style").assertIsDisplayed()
        composeRule.onNodeWithTag("memory_entry_proj-a_billing").performScrollTo().assertIsDisplayed()
        composeRule.onNodeWithTag("memory_delete_global_coding-style").performScrollTo().performClick()
        CollabTestSupport.waitFor("memory entry deleted") {
            runBlocking { app.container.stores!!.memory.snapshot().global.isEmpty() }
        }
        composeRule.waitUntil(10_000) {
            composeRule.onAllNodesWithTag("memory_entry_global_coding-style").fetchSemanticsNodes().isEmpty()
        }
        composeRule.onNodeWithTag("memory_entry_proj-a_billing").assertIsDisplayed()

        composeRule.onNodeWithTag("top_bar_back").performClick()
        waitForTag("settings_screen")
        composeRule.onNodeWithTag("settings_agent").performClick()
        waitForTag("settings_agents_screen")
        composeRule.onNodeWithTag("agent_row_director").performClick()
        waitForTag("settings_agent_screen")
        assertTrue(
            "approval toggle, token-budget field and memory section moved off agent settings",
            listOf(
                "agent_auto_approve_switch",
                "agent_token_budget_field",
                "agent_token_budget_text",
                "director_memory_section",
            ).all { tag -> composeRule.onAllNodesWithTag(tag).fetchSemanticsNodes().isEmpty() },
        )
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
