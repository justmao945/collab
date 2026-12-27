package app.collab

import android.os.SystemClock
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.widget.TextView
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.assertContentDescriptionEquals
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.assertTextContains
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.junit4.createEmptyComposeRule
import androidx.compose.ui.test.onAllNodesWithContentDescription
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performScrollToNode
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.performTextReplacement
import androidx.lifecycle.ViewModelProvider
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import app.collab.model.DEFAULT_AGENT_PROMPT
import app.collab.model.ModelCompletion
import app.collab.model.ModelDelta
import app.collab.model.NodeAgent
import app.collab.model.NodeAgentDetail
import app.collab.model.NodeAgentTool
import app.collab.model.ProjectInfo
import app.collab.model.ToolSpec
import app.collab.model.WorkerCounts
import app.collab.model.WorkerSummary
import app.collab.net.DirectorGateway
import app.collab.provider.ProviderCatalog
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.awaitCancellation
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
class PolishRegressionUiTest {
    @get:Rule
    val composeRule = createEmptyComposeRule()

    private lateinit var app: CollabApplication
    private lateinit var viewModel: CollabViewModel
    private var scenario: ActivityScenario<MainActivity>? = null
    private val density: Float
        get() = InstrumentationRegistry.getInstrumentation().targetContext.resources.displayMetrics.density

    private val agent = NodeAgent(
        id = "p1",
        name = "Builder",
        description = "Implementation",
        provider = "kimi",
        modelAlias = "kimi",
        modelName = "Kimi K2",
        modelId = "k2",
        effort = "low",
        revision = 2,
    )
    private val agentDetail = NodeAgentDetail(
        id = "p1",
        name = "Builder",
        description = "Implementation",
        provider = "kimi",
        modelAlias = "kimi",
        modelName = "Kimi K2",
        modelId = "k2",
        effort = "low",
        revision = 2,
        contextWindow = 1_000_000,
        contextThresholdPercent = 50,
        prompt = "Read-only child prompt",
        tools = listOf(NodeAgentTool("read", "Read files")),
    )
    private val project = ProjectInfo(id = "proj", name = "Collab App", root = "/work", activeWorkers = 1)
    private val worker = WorkerSummary(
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
        counts = WorkerCounts(changedFiles = 1, testEvidence = 1),
    )

    @Before
    fun setUp() {
        app = CollabTestSupport.app()
        CollabTestSupport.grantPermissions()
    }

    @After
    fun tearDown() {
        closeScenario()
        runCatching { runBlocking { app.container.closeForTests() } }
    }

    @Test
    fun composerSupportsInterruptSendTouchTargetsAndSnackbarPlacement() {
        val kimi = InterruptingKimiGateway()
        assertTrue(runBlocking { app.container.resetForTests(FakeUiNodeGateway(), kimi) })
        runBlocking { app.container.stores!!.settings.saveApiKey("test-key") }
        launchAndWait { state -> state.providerKeyPresent[ProviderCatalog.KIMI_CODE] == true }

        composeRule.onNodeWithTag("empty_state").assertIsDisplayed()
        assertTouchTargetAtLeast48Dp("composer_functions_button")
        assertTouchTargetAtLeast48Dp("composer_action_button")
        assertTouchTargetAtLeast48Dp("composer_input")
        composeRule.onNodeWithTag("composer_action_button").assertIsEnabled()
        composeRule.onNodeWithTag("composer_input").assertContentDescriptionEquals("Message Collab")
        composeRule.onNodeWithContentDescription("Open functions").assertIsDisplayed()
        val functionsBounds = composeRule.onNodeWithTag("composer_functions_button")
            .fetchSemanticsNode().boundsInRoot
        val inputBounds = composeRule.onNodeWithTag("composer_input").fetchSemanticsNode().boundsInRoot
        val sendBounds = composeRule.onNodeWithTag("composer_action_button").fetchSemanticsNode().boundsInRoot
        assertTrue("apps button must be left of input", functionsBounds.right <= inputBounds.left + 1f)
        assertTrue("send button must stay right of input", inputBounds.right <= sendBounds.left + 1f)

        // Multi-line draft grows the composer; the snackbar still sits above it.
        composeRule.onNodeWithTag("composer_input").performClick()
        composeRule.onNodeWithTag("composer_input").performTextInput("Line one\nLine two\nLine three")
        composeRule.waitForIdle()
        SystemClock.sleep(350)
        runOnMain { viewModel.saveApiKey(ProviderCatalog.KIMI_CODE, "") }
        waitForText("Enter an API key first.")
        val snackbarBounds = composeRule.onNodeWithText("Enter an API key first.")
            .fetchSemanticsNode().boundsInRoot
        val composerBounds = composeRule.onNodeWithTag("composer_action_button")
            .fetchSemanticsNode().boundsInRoot
        assertTrue(
            "snackbar must sit above the composer",
            snackbarBounds.bottom <= composerBounds.top + 1f,
        )

        composeRule.onNodeWithTag("composer_input").performTextReplacement("First prompt")
        composeRule.waitForIdle()
        composeRule.onNodeWithTag("composer_action_button").performClick()
        CollabTestSupport.waitFor("first stream started") { kimi.firstStarted.isCompleted }
        CollabTestSupport.waitFor("director running") { viewModel.uiState.value.directorActive }
        assertTrue("draft cleared on send", inputText("composer_input").isEmpty())

        // The running Director never turns the right action into STOP or disables input/send.
        composeRule.onNodeWithTag("composer_input").performClick()
        composeRule.onNodeWithTag("composer_input").performTextInput("Latest prompt")
        composeRule.waitForIdle()
        assertEquals("Latest prompt", inputText("composer_input"))
        composeRule.onNodeWithTag("composer_action_button").assertIsEnabled()
        assertTrue(
            "no Director stop action may remain",
            composeRule.onAllNodesWithContentDescription("Stop Collab", useUnmergedTree = true)
                .fetchSemanticsNodes().isEmpty(),
        )
        composeRule.onNodeWithTag("composer_action_button").performClick()
        CollabTestSupport.waitFor("old stream cancelled") { kimi.firstCancelled.isCompleted }
        CollabTestSupport.waitFor("latest stream started") { kimi.secondStarted.isCompleted }
        assertTrue("latest draft cleared on send", inputText("composer_input").isEmpty())

        kimi.secondRelease.complete(Unit)
        CollabTestSupport.waitFor("latest answer persisted") {
            viewModel.uiState.value.timeline.any { it.content == "Latest answer" }
        }
        waitForMarkdown("Latest answer")
        CollabTestSupport.waitFor("latest prompt done") { !viewModel.uiState.value.directorActive }
        val timeline = viewModel.uiState.value.timeline
        val oldUser = timeline.single { it.role == "user" && it.content == "First prompt" }
        val latestUser = timeline.single { it.role == "user" && it.content == "Latest prompt" }
        assertTrue(timeline.none { it.content == "Old answer" })
        assertEquals(1, timeline.count { it.content == "Latest answer" })
        assertTrue(timeline.any { it.status == "stopped" && it.content == "Old partial" })
        assertTrue(
            "old cancellation cleanup must precede the replacement user row",
            timeline.indexOfFirst { it.status == "stopped" } in
                (timeline.indexOf(oldUser) + 1) until timeline.indexOf(latestUser),
        )
        val statuses = runBlocking {
            app.container.stores!!.chat.getPrompt(oldUser.id)?.status to
                app.container.stores!!.chat.getPrompt(latestUser.id)?.status
        }
        assertEquals("cancelled" to "done", statuses)
        assertTrue(composeRule.onAllNodesWithTag("assistant_activity").fetchSemanticsNodes().isEmpty())
    }

    @Test
    fun functionGridGeometryAndChildAgentsBackReturnsToAgents() {
        val gateway = FakeUiNodeGateway().apply {
            projects = listOf(project)
            agents = listOf(agent)
            agentDetails = mapOf("p1" to agentDetail)
            workers = listOf(worker)
        }
        assertTrue(runBlocking { app.container.resetForTests(gateway, FakeUiKimiGateway()) })
        runBlocking {
            val stores = app.container.stores!!
            stores.cache.savePaired(CollabTestSupport.pairedNode())
            stores.todos.add("Ship release")
        }
        launchAndWait { it.workers.isNotEmpty() && it.todo.isNotEmpty() && it.agents.isNotEmpty() }

        openFunctions()
        val tasksBounds = composeRule.onNodeWithTag("function_item_tasks").fetchSemanticsNode().boundsInRoot
        val settingsBounds = composeRule.onNodeWithTag("function_item_settings").fetchSemanticsNode().boundsInRoot
        val spacerBounds = composeRule.onAllNodesWithTag("function_sheet_spacer").fetchSemanticsNodes()
            .map { it.boundsInRoot }
        val gridBounds = composeRule.onNodeWithTag("function_sheet_grid").fetchSemanticsNode().boundsInRoot
        assertEquals(2, spacerBounds.size)
        assertEquals("equal-width grid cells", tasksBounds.width, settingsBounds.width, 1f)
        spacerBounds.forEach {
            assertEquals("empty cell matches width", settingsBounds.width, it.width, 1f)
        }
        assertTrue("cells ordered left to right", tasksBounds.right <= settingsBounds.left + 1f)
        assertTrue("cells ordered left to right", settingsBounds.right <= spacerBounds.first().left + 1f)
        assertTrue("empty cells sit inside the grid", spacerBounds.last().right <= gridBounds.right + 1f)
        assertTrue(
            "document destination must be absent",
            composeRule.onAllNodesWithTag("function_item_documents").fetchSemanticsNodes().isEmpty(),
        )
        assertTouchTargetAtLeast48Dp("function_item_tasks")
        assertTouchTargetAtLeast48Dp("function_item_settings")
        val functionPanelBottom = composeRule.onNodeWithTag("function_sheet")
            .fetchSemanticsNode().boundsInRoot.bottom
        val composerTop = composeRule.onNodeWithTag("composer_action_button")
            .fetchSemanticsNode().boundsInRoot.top
        assertTrue(
            "functions panel must sit above the composer instead of covering it",
            functionPanelBottom <= composerTop + 1f,
        )

        composeRule.onNodeWithTag("function_item_tasks").performClick()
        waitForTag("tasks_screen")
        waitForText("Chat plan")
        assertTrue(
            "manual todo input must be removed",
            composeRule.onAllNodesWithTag("todo_add_input").fetchSemanticsNodes().isEmpty(),
        )
        assertTrue(
            "manual todo button must be removed",
            composeRule.onAllNodesWithTag("todo_add_button").fetchSemanticsNodes().isEmpty(),
        )
        assertTouchTargetAtLeast48Dp("top_bar_back")
        assertTouchTargetAtLeast48Dp("worker_card_open_w1")
        assertTouchTargetAtLeast48Dp("tasks_refresh")
        assertTrue(
            "Child agents entry must be removed from Tasks",
            composeRule.onAllNodesWithTag("tasks_profiles_link").fetchSemanticsNodes().isEmpty(),
        )
        composeRule.onNodeWithTag("top_bar_back").performClick()
        waitForTag("chat_screen")
        openFunctions()
        composeRule.onNodeWithTag("function_item_settings").performClick()
        waitForTag("settings_screen")
        composeRule.onNodeWithTag("settings_agent").performClick()
        waitForTag("settings_agents_screen")
        composeRule.onNodeWithTag("agent_row_children").performClick()
        waitForTag("settings_child_agents_screen")
        waitForTag("child_agent_row_p1")
        assertTrue(
            "Child agents must not show chat provider sign-in state",
            composeRule.onAllNodesWithText("Signed in", substring = true)
                .fetchSemanticsNodes().isEmpty(),
        )
        composeRule.onNodeWithTag("child_agent_row_p1").performClick()
        waitForTag("settings_child_agent_detail_screen")
        waitForTag("child_agent_detail_summary")
        composeRule.onNodeWithTag("child_agent_prompt_toggle").performClick()
        waitForText("Read-only child prompt")
        assertTrue(
            "Built-in child agent detail is read-only with no editor/archive controls",
            composeRule.onAllNodesWithTag("child_profile_edit_screen").fetchSemanticsNodes().isEmpty() &&
                composeRule.onAllNodesWithTag("profile_save_button").fetchSemanticsNodes().isEmpty() &&
                composeRule.onAllNodesWithTag("agent_autosave").fetchSemanticsNodes().isEmpty() &&
                composeRule.onAllNodesWithText("Archive").fetchSemanticsNodes().isEmpty(),
        )
        composeRule.onNodeWithTag("top_bar_back").performClick()
        waitForTag("settings_child_agents_screen")
        composeRule.onNodeWithTag("top_bar_back").performClick()
        waitForTag("settings_agents_screen")
        composeRule.onNodeWithTag("top_bar_back").performClick()
        waitForTag("settings_screen")
    }

    private class InterruptingKimiGateway : DirectorGateway {
        val firstStarted = CompletableDeferred<Unit>()
        val firstCancelled = CompletableDeferred<Unit>()
        val secondStarted = CompletableDeferred<Unit>()
        val secondRelease = CompletableDeferred<Unit>()
        private val calls = AtomicInteger(0)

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
            if (calls.getAndIncrement() == 0) {
                onDelta(ModelDelta(content = "Old partial"))
                firstStarted.complete(Unit)
                try {
                    awaitCancellation()
                } finally {
                    firstCancelled.complete(Unit)
                }
            }
            secondStarted.complete(Unit)
            secondRelease.await()
            onDelta(ModelDelta(content = "Latest answer"))
            return ModelCompletion(
                content = "Latest answer",
                reasoning = null,
                toolCalls = emptyList(),
                usage = null,
                finishReason = "stop",
            )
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

    private fun launchAndWait(ready: (CollabUiState) -> Boolean = { true }) {
        val launched = ActivityScenario.launch(MainActivity::class.java)
        scenario = launched
        attachViewModel()
        CollabTestSupport.waitFor("ui loaded") {
            !viewModel.uiState.value.loading && ready(viewModel.uiState.value)
        }
        composeRule.waitForIdle()
    }

    private fun attachViewModel() {
        val current = requireNotNull(scenario)
        current.onActivity { activity ->
            activity.window.clearFlags(WindowManager.LayoutParams.FLAG_SECURE)
            viewModel = ViewModelProvider(activity)[CollabViewModel::class.java]
        }
        CollabTestSupport.waitFor("view model loaded") { !viewModel.uiState.value.loading }
        composeRule.waitForIdle()
    }

    private fun closeScenario() {
        runCatching { scenario?.close() }
        scenario = null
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
            composeRule.onAllNodesWithText(text, substring = true, useUnmergedTree = true)
                .fetchSemanticsNodes().isNotEmpty()
        }
        composeRule.waitForIdle()
    }

    private fun waitForMarkdown(markdown: String) {
        composeRule.waitUntil(10_000) { findMarkdownTextView(markdown) != null }
        composeRule.waitForIdle()
    }

    private fun findMarkdownTextView(markdown: String): TextView? {
        val found = AtomicReference<TextView?>()
        val current = scenario ?: return null
        current.onActivity { activity ->
            val views = mutableListOf<View>()
            fun collect(view: View) {
                views += view
                if (view is ViewGroup) {
                    for (index in 0 until view.childCount) collect(view.getChildAt(index))
                }
            }
            collect(activity.window.decorView)
            found.set(
                views.filterIsInstance<TextView>()
                    .firstOrNull { it.contentDescription == markdown },
            )
        }
        return found.get()
    }

    private fun waitForInput(tag: String, expected: String) {
        composeRule.waitUntil(10_000) {
            runCatching { inputText(tag) == expected }.getOrDefault(false)
        }
        composeRule.waitForIdle()
    }

    private fun inputText(tag: String): String {
        val node = composeRule.onNodeWithTag(tag).fetchSemanticsNode()
        return node.config.getOrNull(SemanticsProperties.EditableText)?.text
            ?: node.config.getOrNull(SemanticsProperties.Text)?.joinToString("") { it.text }
            ?: ""
    }

    private fun assertTouchTargetAtLeast48Dp(tag: String) {
        val bounds = composeRule.onNodeWithTag(tag).fetchSemanticsNode().boundsInRoot
        val minPx = 48f * density - 0.5f
        assertTrue(
            "$tag width ${bounds.width}px must be >= 48dp (${48 * density}px)",
            bounds.width >= minPx,
        )
        assertTrue(
            "$tag height ${bounds.height}px must be >= 48dp (${48 * density}px)",
            bounds.height >= minPx,
        )
    }

    private fun runOnMain(block: () -> Unit) {
        scenario?.onActivity { block() } ?: block()
    }
}
