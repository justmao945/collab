package app.collab

import android.os.SystemClock
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.widget.TextView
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
import app.collab.data.SyncCursor
import app.collab.model.ChildProfile
import app.collab.model.DEFAULT_AGENT_PROMPT
import app.collab.model.ModelCompletion
import app.collab.model.ModelDelta
import app.collab.model.ModelInfo
import app.collab.model.ProfileWriteRequest
import app.collab.model.ProjectInfo
import app.collab.model.ToolSpec
import app.collab.model.WorkerSnapshot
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

    private val model = ModelInfo(
        alias = "kimi",
        name = "Kimi K2",
        provider = "kimi",
        modelId = "k2",
        efforts = listOf("low", "high"),
        defaultEffort = "high",
    )
    private val project = ProjectInfo(id = "proj", name = "Collab App")
    private val profile = ChildProfile(
        id = "p1",
        slug = "builder",
        name = "Builder",
        intendedUse = "Implementation",
        prompt = "Write code carefully",
        modelAlias = "kimi",
        effort = "low",
        revision = 2,
        archived = false,
    )
    private val worker = WorkerSnapshot(
        id = "w1",
        projectId = "proj",
        profileId = "p1",
        profileRevision = 2,
        name = "Builder",
        modelAlias = "kimi",
        modelName = "Kimi K2",
        effort = "high",
        brief = "Fix bug",
        status = "running",
        currentActivity = "Editing files",
        turn = 3,
        createdAt = 1000,
        updatedAt = 2000,
        result = "Partial result",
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
        composeRule.onNodeWithTag("composer_action_button").assertIsNotEnabled()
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
    fun functionGridGeometryAndChildAgentsBackReturnsToTasks() {
        val gateway = FakeUiNodeGateway().apply {
            projects = listOf(project)
            models = listOf(model)
            profiles = listOf(profile)
            workers = listOf(worker)
        }
        assertTrue(runBlocking { app.container.resetForTests(gateway, FakeUiKimiGateway()) })
        runBlocking {
            val stores = app.container.stores!!
            stores.cache.replaceSnapshot(
                projects = listOf(project),
                models = listOf(model),
                profiles = listOf(profile),
                workers = listOf(worker),
                cursor = SyncCursor(epoch = "e-ui", lastSeq = 0, headSeq = 0),
            )
            stores.cache.savePaired(CollabTestSupport.pairedNode())
            stores.todos.add("Ship release")
        }
        launchAndWait { it.workers.isNotEmpty() && it.todo.isNotEmpty() }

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
        waitForText("Director plan")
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

        composeRule.onNodeWithTag("tasks_list").performScrollToNode(hasTestTag("tasks_profiles_link"))
        composeRule.onNodeWithTag("tasks_profiles_link").performClick()
        waitForTag("settings_child_agents_screen")
        composeRule.onNodeWithTag("top_bar_back").performClick()
        waitForTag("tasks_screen")

        composeRule.onNodeWithTag("tasks_list").performScrollToNode(hasTestTag("tasks_profiles_link"))
        composeRule.onNodeWithTag("tasks_profiles_link").performClick()
        waitForTag("settings_child_agents_screen")
        waitForTag("profile_row_p1")
        composeRule.onNodeWithTag("profile_row_p1").performClick()
        waitForTag("child_profile_edit_screen")
        waitForText("Revision 2")
        composeRule.onNodeWithTag("top_bar_back").performClick()
        waitForTag("settings_child_agents_screen")
        composeRule.onNodeWithTag("top_bar_back").performClick()
        waitForTag("tasks_screen")
    }

    @Test
    fun profileRevisionConflictRefreshesRevisionAndRetriesSave() {
        val gateway = FakeUiNodeGateway().apply {
            projects = listOf(project)
            models = listOf(model)
            profiles = listOf(profile)
        }
        assertTrue(runBlocking { app.container.resetForTests(gateway, FakeUiKimiGateway()) })
        runBlocking {
            val stores = app.container.stores!!
            stores.cache.replaceSnapshot(
                projects = listOf(project),
                models = listOf(model),
                profiles = listOf(profile),
                workers = emptyList(),
                cursor = SyncCursor(epoch = "e-ui", lastSeq = 0, headSeq = 0),
            )
            stores.cache.savePaired(CollabTestSupport.pairedNode())
        }
        launchAndWait { it.profiles.isNotEmpty() && it.pairedNode != null }

        openFunctions()
        composeRule.onNodeWithTag("function_item_settings").performClick()
        waitForTag("settings_screen")
        composeRule.onNodeWithTag("settings_agent").performClick()
        waitForTag("settings_agent_screen")
        composeRule.onNodeWithTag("settings_child_agents_row").performScrollTo().performClick()
        waitForTag("settings_child_agents_screen")
        waitForTag("profile_row_p1")
        composeRule.onNodeWithTag("profile_row_p1").performClick()
        waitForTag("child_profile_edit_screen")
        waitForInput("profile_name_input", "Builder")

        gateway.profileConflictsRemaining = 1
        composeRule.onNodeWithTag("profile_effort_field").performScrollTo().performClick()
        waitForTag("profile_effort_field:option:high")
        composeRule.onNodeWithTag("profile_effort_field:option:high").performClick()
        composeRule.waitForIdle()
        composeRule.onNodeWithTag("profile_save_button").performScrollTo()
        composeRule.onNodeWithTag("profile_save_button").performClick()
        CollabTestSupport.waitFor("conflicting save attempt") { gateway.profileWrites.size == 1 }
        waitForText("Revision 3")

        composeRule.onNodeWithTag("profile_save_button").performScrollTo()
        composeRule.onNodeWithTag("profile_save_button").performClick()
        CollabTestSupport.waitFor("retried save") { gateway.profileWrites.size == 2 }
        waitForTag("settings_child_agents_screen")
        val writes = gateway.profileWrites.toList()
        assertEquals(2, writes[0].revision)
        assertEquals("fresh revision from conflict sync", 3, writes[1].revision)
        assertEquals("high", writes[1].effort)
        assertEquals(4, gateway.profiles.first { it.id == "p1" }.revision)
    }

    @Test
    fun workerSteerAndAgentEffortSurviveActivityRecreation() {
        val gateway = FakeUiNodeGateway().apply {
            projects = listOf(project)
            models = listOf(model)
            profiles = listOf(profile)
            workers = listOf(worker)
        }
        assertTrue(runBlocking { app.container.resetForTests(gateway, FakeUiKimiGateway()) })
        runBlocking {
            val stores = app.container.stores!!
            stores.cache.replaceSnapshot(
                projects = listOf(project),
                models = listOf(model),
                profiles = listOf(profile),
                workers = listOf(worker),
                cursor = SyncCursor(epoch = "e-ui", lastSeq = 0, headSeq = 0),
            )
            stores.cache.savePaired(CollabTestSupport.pairedNode())
        }
        launchAndWait { it.workers.isNotEmpty() }

        runOnMain { viewModel.navigate(AppRoute.WorkerDetail("w1")) }
        waitForTag("worker_detail_screen")
        composeRule.onNodeWithTag("worker_detail_steer_input").performTextInput("Keep steering draft")
        composeRule.waitForIdle()
        scenario!!.recreate()
        attachViewModel()
        waitForTag("worker_detail_screen")
        waitForInput("worker_detail_steer_input", "Keep steering draft")

        runOnMain { viewModel.navigate(AppRoute.Agent) }
        waitForTag("settings_agent_screen")
        waitForTag("agent_prompt_text")
        // The Director prompt is the built-in read-only text: there is no editable field, even
        // after expanding the full prompt.
        composeRule.onNodeWithTag("agent_prompt_text").assertTextContains(DEFAULT_AGENT_PROMPT)
        assertTrue(
            "Agent prompt must not be editable",
            composeRule.onAllNodesWithTag("agent_prompt_input").fetchSemanticsNodes().isEmpty(),
        )
        composeRule.onNodeWithTag("agent_prompt_toggle").performScrollTo().performClick()
        composeRule.waitForIdle()
        composeRule.onNodeWithTag("agent_prompt_text").assertTextContains(DEFAULT_AGENT_PROMPT)
        assertTrue(
            "Expanded agent prompt must stay read-only",
            composeRule.onAllNodesWithTag("agent_prompt_input").fetchSemanticsNodes().isEmpty(),
        )
        composeRule.onNodeWithTag("agent_effort_max").performScrollTo().performClick()
        composeRule.waitForIdle()
        scenario!!.recreate()
        attachViewModel()
        waitForTag("settings_agent_screen")
        composeRule.onNodeWithTag("agent_effort_max").assertIsSelected()
        composeRule.onNodeWithTag("agent_prompt_text").assertTextContains(DEFAULT_AGENT_PROMPT)
    }

    @Test
    fun largeModelsBlankSaveIsDisabledAndMissingKeyTestIsLocalized() {
        assertTrue(runBlocking { app.container.resetForTests(FakeUiNodeGateway(), FakeUiKimiGateway()) })
        launchAndWait { it.pairedNode == null }

        openFunctions()
        composeRule.onNodeWithTag("function_item_settings").performClick()
        waitForTag("settings_screen")
        composeRule.onNodeWithTag("settings_large_models").performClick()
        waitForTag("large_models_screen")
        waitForTag("kimi_key_input")
        composeRule.onNodeWithTag("kimi_save_button").assertIsNotEnabled()

        composeRule.onNodeWithTag("kimi_test_button").performClick()
        waitForText("Enter or save an API key first.")
        composeRule.onNodeWithText("Enter or save an API key first.").assertIsDisplayed()
        assertTrue(
            "missing-key test must not leak raw fallback error",
            composeRule.onAllNodesWithText("Connection test failed", substring = true)
                .fetchSemanticsNodes().isEmpty(),
        )

        composeRule.onNodeWithTag("kimi_key_input").performTextInput("sk-local-test")
        composeRule.waitForIdle()
        composeRule.onNodeWithTag("kimi_save_button").performClick()
        CollabTestSupport.waitFor("key saved") {
            viewModel.uiState.value.providerKeyPresent[ProviderCatalog.KIMI_CODE] == true
        }
        composeRule.waitForIdle()
        composeRule.onNodeWithTag("kimi_clear_button").performScrollTo().performClick()
        CollabTestSupport.waitFor("key cleared") {
            viewModel.uiState.value.providerKeyPresent[ProviderCatalog.KIMI_CODE] != true
        }
        composeRule.waitForIdle()
        composeRule.onNodeWithTag("kimi_save_button").assertIsNotEnabled()
        assertTrue("clear empties key field", inputText("kimi_key_input").isEmpty())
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
