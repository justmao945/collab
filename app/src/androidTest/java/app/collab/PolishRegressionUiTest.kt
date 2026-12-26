package app.collab

import android.os.SystemClock
import android.view.WindowManager
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.assertContentDescriptionEquals
import androidx.compose.ui.test.assertIsDisplayed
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
import app.collab.model.KimiCompletion
import app.collab.model.KimiDelta
import app.collab.model.ModelInfo
import app.collab.model.ProfileWriteRequest
import app.collab.model.ProjectInfo
import app.collab.model.ToolSpec
import app.collab.model.WorkerSnapshot
import app.collab.net.KimiGateway
import java.util.concurrent.atomic.AtomicReference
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
    fun composerThreeStatesTouchTargetsAndSnackbarPlacement() {
        val kimi = GatedKimiGateway()
        assertTrue(runBlocking { app.container.resetForTests(FakeUiNodeGateway(), kimi) })
        runBlocking {
            app.container.stores!!.settings.saveApiKey("test-key")
        }
        launchAndWait { state -> state.kimiKeyPresent }

        composeRule.onNodeWithTag("empty_state").assertIsDisplayed()
        assertTouchTargetAtLeast48Dp("composer_action_button")
        assertTouchTargetAtLeast48Dp("composer_input")
        composeRule.onNodeWithTag("composer_input")
            .assertContentDescriptionEquals("Message Super Agent")
        composeRule.onNodeWithContentDescription("Open functions").assertIsDisplayed()

        // Multi-line draft grows the composer; the snackbar still sits above it.
        composeRule.onNodeWithTag("composer_input").performClick()
        composeRule.onNodeWithTag("composer_input").performTextInput("Line one\nLine two\nLine three")
        composeRule.waitForIdle()
        SystemClock.sleep(350)
        runOnMain { viewModel.saveApiKey("") }
        waitForText("Enter an API key first.")
        val snackbarBounds = composeRule.onNodeWithText("Enter an API key first.")
            .fetchSemanticsNode().boundsInRoot
        val composerBounds = composeRule.onNodeWithTag("composer_action_button")
            .fetchSemanticsNode().boundsInRoot
        assertTrue(
            "snackbar must sit above the composer: snackbar.bottom=${snackbarBounds.bottom}, " +
                "composer.top=${composerBounds.top}",
            snackbarBounds.bottom <= composerBounds.top + 1f,
        )

        // Text entered => SEND; send => STOP while the model call is running.
        composeRule.onNodeWithTag("composer_input").performTextReplacement("Hello agent")
        composeRule.waitForIdle()
        waitForContentDescription("Send message")
        composeRule.onNodeWithTag("composer_action_button").performClick()
        CollabTestSupport.waitFor("director running") { viewModel.uiState.value.directorActive }
        CollabTestSupport.waitFor("kimi stream started") { kimi.started.isCompleted }
        waitForContentDescription("Stop Super Agent")
        assertTrue("draft cleared on send", inputText("composer_input").isEmpty())

        // Typing while running keeps STOP, and stopping retains the typed draft.
        composeRule.onNodeWithTag("composer_input").performClick()
        composeRule.onNodeWithTag("composer_input").performTextInput("keep this draft")
        composeRule.waitForIdle()
        waitForContentDescription("Stop Super Agent")
        composeRule.onNodeWithTag("composer_action_button").performClick()
        CollabTestSupport.waitFor("director stopped") { !viewModel.uiState.value.directorActive }
        waitForContentDescription("Send message")
        assertEquals("keep this draft", inputText("composer_input"))
        kimi.release.complete(Unit)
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
        val documentsBounds = composeRule.onNodeWithTag("function_item_documents").fetchSemanticsNode().boundsInRoot
        val settingsBounds = composeRule.onNodeWithTag("function_item_settings").fetchSemanticsNode().boundsInRoot
        val spacerBounds = composeRule.onNodeWithTag("function_sheet_spacer").fetchSemanticsNode().boundsInRoot
        val gridBounds = composeRule.onNodeWithTag("function_sheet_grid").fetchSemanticsNode().boundsInRoot
        assertEquals("three equal-width grid cells", tasksBounds.width, documentsBounds.width, 1f)
        assertEquals("three equal-width grid cells", documentsBounds.width, settingsBounds.width, 1f)
        assertEquals("empty fourth cell matches width", settingsBounds.width, spacerBounds.width, 1f)
        assertTrue("cells ordered left to right", tasksBounds.right <= documentsBounds.left + 1f)
        assertTrue("cells ordered left to right", documentsBounds.right <= settingsBounds.left + 1f)
        assertTrue("cells ordered left to right", settingsBounds.right <= spacerBounds.left + 1f)
        assertTrue("empty fourth cell sits inside the grid", spacerBounds.right <= gridBounds.right + 1f)
        assertTouchTargetAtLeast48Dp("function_item_tasks")
        assertTouchTargetAtLeast48Dp("function_item_documents")
        assertTouchTargetAtLeast48Dp("function_item_settings")

        composeRule.onNodeWithTag("function_item_tasks").performClick()
        waitForTag("tasks_screen")
        waitForText("Director to-do")
        assertTouchTargetAtLeast48Dp("top_bar_back")
        assertTouchTargetAtLeast48Dp("todo_add_input")
        assertTouchTargetAtLeast48Dp("todo_add_button")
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
    fun documentEditorRotationConflictReloadAndMissingDocumentState() {
        assertTrue(runBlocking { app.container.resetForTests(FakeUiNodeGateway(), FakeUiKimiGateway()) })
        val docId: String
        val goneId: String
        runBlocking {
            val docs = app.container.stores!!.documents
            docId = docs.create("Spec", "Draft body").id
            goneId = docs.create("Gone soon", "Temporary body").id
        }
        launchAndWait { it.documentsLoaded && it.documents.size == 2 }

        openFunctions()
        composeRule.onNodeWithTag("function_item_documents").performClick()
        waitForTag("documents_screen")
        composeRule.onNodeWithTag("document_row_$docId").performClick()
        waitForTag("document_preview_screen")
        composeRule.onNodeWithTag("document_edit_button").performClick()
        waitForTag("document_editor_screen")
        waitForInput("document_title_input", "Spec")

        composeRule.onNodeWithTag("document_title_input").performTextReplacement("Spec draft")
        composeRule.onNodeWithTag("document_content_input").performTextReplacement("Draft body v2")
        composeRule.waitForIdle()
        scenario!!.recreate()
        attachViewModel()
        waitForTag("document_editor_screen")
        waitForInput("document_title_input", "Spec draft")
        assertEquals("Draft body v2", inputText("document_content_input"))

        // Agent Node-side update after the editor started: saving conflicts and reload adopts it.
        runBlocking {
            app.container.stores!!.documents.update(docId, "Node title", "Node body v2", expectedVersion = 1)
        }
        composeRule.waitForIdle()
        composeRule.onNodeWithTag("document_save_button").performClick()
        waitForTag("document_conflict_reload")
        composeRule.onNodeWithTag("document_conflict_reload").performClick()
        waitForInput("document_title_input", "Node title")
        assertEquals("Node body v2", inputText("document_content_input"))

        composeRule.onNodeWithTag("document_content_input").performTextReplacement("Merged body v3")
        composeRule.onNodeWithTag("document_save_button").performClick()
        waitForTag("document_preview_screen")
        val saved = runBlocking { app.container.stores!!.documents.get(docId) }
        assertEquals(3, saved?.version)
        assertEquals("Merged body v3", saved?.content)

        // A document deleted while editing must surface a not-found state, not endless loading.
        composeRule.onNodeWithTag("top_bar_back").performClick()
        waitForTag("documents_screen")
        composeRule.onNodeWithTag("document_row_$goneId").performClick()
        waitForTag("document_preview_screen")
        composeRule.onNodeWithTag("document_edit_button").performClick()
        waitForTag("document_editor_screen")
        waitForInput("document_title_input", "Gone soon")
        runBlocking { app.container.stores!!.documents.delete(goneId) }
        waitForText("Document not found.")
        composeRule.onNodeWithText("Document not found.").assertIsDisplayed()
        assertTrue(
            "missing document must not keep showing loading copy",
            composeRule.onAllNodesWithText("Loading document…").fetchSemanticsNodes().isEmpty(),
        )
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
        composeRule.onNodeWithTag("agent_prompt_toggle").performClick()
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
        CollabTestSupport.waitFor("key saved") { viewModel.uiState.value.kimiKeyPresent }
        composeRule.waitForIdle()
        composeRule.onNodeWithTag("kimi_clear_button").performClick()
        CollabTestSupport.waitFor("key cleared") { !viewModel.uiState.value.kimiKeyPresent }
        composeRule.waitForIdle()
        composeRule.onNodeWithTag("kimi_save_button").assertIsNotEnabled()
        assertTrue("clear empties key field", inputText("kimi_key_input").isEmpty())
    }

    private class GatedKimiGateway : KimiGateway {
        val started = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()

        override suspend fun streamChat(
            apiKey: String,
            messages: JsonArray,
            tools: List<ToolSpec>,
            reasoningEffort: String,
            onDelta: (KimiDelta) -> Unit,
        ): KimiCompletion {
            started.complete(Unit)
            release.await()
            return KimiCompletion(
                content = "Done",
                reasoning = null,
                toolCalls = emptyList(),
                usage = null,
                finishReason = "stop",
            )
        }

        override suspend fun webSearch(
            apiKey: String,
            query: String,
            count: Int,
            needContent: Boolean,
        ): String = """{"search_results":[]}"""

        override suspend fun fetch(apiKey: String, url: String): String = """{"content":""}"""

        override suspend fun testApiKey(apiKey: String) = Unit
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
        composeRule.onNodeWithTag("composer_action_button").performClick()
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

    private fun waitForContentDescription(description: String) {
        composeRule.waitUntil(10_000) {
            composeRule.onAllNodesWithContentDescription(description, useUnmergedTree = true)
                .fetchSemanticsNodes().isNotEmpty()
        }
        composeRule.waitForIdle()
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
