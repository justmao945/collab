package app.collab

import android.graphics.Bitmap
import android.os.SystemClock
import android.text.method.LinkMovementMethod
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.widget.TextView
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createEmptyComposeRule
import androidx.compose.ui.test.longClick
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.swipe
import androidx.compose.ui.test.swipeDown
import androidx.compose.ui.test.swipeUp
import androidx.lifecycle.ViewModelProvider
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import app.collab.db.TimelineMessageEntity
import app.collab.director.DirectorPhase
import app.collab.model.ModelCompletion
import app.collab.model.ModelDelta
import app.collab.model.ModelToolCall
import app.collab.model.ToolSpec
import app.collab.net.DirectorGateway
import java.io.File
import java.io.FileOutputStream
import java.util.concurrent.atomic.AtomicInteger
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

/**
 * Instrumented coverage for activity attached to the current assistant reply, the single
 * stick-to-bottom follow, the visible worker completion notice and selectable chat text.
 */
@RunWith(AndroidJUnit4::class)
class ChatTimelineUiTest {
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
    fun activityStatusFollowsPendingReplyThroughStreamingToolsAndCompletion() {
        val kimi = PhaseTimelineKimiGateway()
        reset(kimi)
        launchAndWait()

        assertTrue(
            "no assistant activity while idle",
            composeRule.onAllNodesWithTag("assistant_activity").fetchSemanticsNodes().isEmpty(),
        )
        composeRule.onNodeWithTag("composer_input").performTextInput("Audit the layout")
        composeRule.waitForIdle()
        composeRule.onNodeWithTag("composer_action_button").performClick()
        CollabTestSupport.waitFor("thinking stream started") { kimi.streamStarted.isCompleted }
        waitForTag("assistant_activity")
        composeRule.onNodeWithText("Thinking…", substring = true).assertIsDisplayed()
        assertActivityInsideAssistantTimelineRow()
        assertTrue(
            "old fixed working slot must be removed",
            composeRule.onAllNodesWithTag("working_indicator_slot").fetchSemanticsNodes().isEmpty(),
        )

        kimi.emitContent.complete(Unit)
        waitForMarkdown("Partial")
        assertEquals(DirectorPhase.RESPONDING, viewModel.uiState.value.directorPhase)
        composeRule.waitUntil(10_000) {
            composeRule.onAllNodesWithTag("assistant_activity").fetchSemanticsNodes().isEmpty()
        }
        assertTrue("no Replying… once text exists", composeRule.onAllNodesWithText("Replying…", substring = true).fetchSemanticsNodes().isEmpty())
        assertEquals(1, composeRule.onAllNodesWithTag("timeline_assistant").fetchSemanticsNodes().size)

        kimi.finishFirstRound.complete(Unit)
        CollabTestSupport.waitFor("tool started") { kimi.toolStarted.isCompleted }
        waitForText("Calling tools…")
        assertEquals(
            "tool phase must not add a second pending reply",
            1,
            composeRule.onAllNodesWithTag("timeline_assistant").fetchSemanticsNodes().size,
        )
        assertTrue("partial answer must remain in the same reply", findMarkdownTextView("Partial")?.isShown == true)
        assertActivityInsideAssistantTimelineRow()

        kimi.releaseTool.complete(Unit)
        CollabTestSupport.waitFor("director idle") { !viewModel.uiState.value.directorActive }
        waitForMarkdown("Latest answer")
        composeRule.waitUntil(10_000) {
            composeRule.onAllNodesWithTag("assistant_activity").fetchSemanticsNodes().isEmpty()
        }
        assertTrue(composeRule.onAllNodesWithText("Thinking…", substring = true).fetchSemanticsNodes().isEmpty())
        assertTrue(composeRule.onAllNodesWithText("Calling tools…", substring = true).fetchSemanticsNodes().isEmpty())
    }

    @Test
    fun stickToBottomFollowsOnlyWhileTheReaderIsAtTheEnd() {
        reset()
        seedTimeline(
            (0 until 8).map { index ->
                TimelineMessageEntity(
                    id = "history-$index",
                    role = "user",
                    content = "history item $index\n" + filler(),
                    createdAt = (index + 1).toLong(),
                    status = "complete",
                )
            },
        )
        launchAndWait()

        // Initial content opens at the newest row.
        waitForText("history item 7")

        // Reading history: the user scrolls away from the end.
        repeat(3) {
            composeRule.onNodeWithTag("timeline_list").performTouchInput { swipeDown() }
            composeRule.waitForIdle()
        }
        assertTrue(
            "the newest row must be off screen after scrolling up",
            composeRule.onAllNodesWithText("history item 7", substring = true, useUnmergedTree = true)
                .fetchSemanticsNodes().isEmpty(),
        )

        // A new row must not yank a reader who is away from the end.
        appendRow(
            TimelineMessageEntity(
                id = "history-8",
                role = "user",
                content = "history item 8",
                createdAt = 9,
                status = "complete",
            ),
        )
        SystemClock.sleep(500)
        composeRule.waitForIdle()
        assertTrue(
            "a reader away from the end must not be yanked to the newest row",
            composeRule.onAllNodesWithText("history item 8", useUnmergedTree = true)
                .fetchSemanticsNodes().isEmpty(),
        )

        // Returning to the bottom latches following back on for later rows.
        repeat(4) {
            composeRule.onNodeWithTag("timeline_list").performTouchInput { swipeUp() }
            composeRule.waitForIdle()
        }
        waitForText("history item 8")
        appendRow(
            TimelineMessageEntity(
                id = "history-9",
                role = "user",
                content = "history item 9",
                createdAt = 10,
                status = "complete",
            ),
        )
        waitForText("history item 9")
    }

    @Test
    fun smallUpwardDragReleasesFollowUntilDraggedBackToBottom() {
        reset()
        seedTimeline((0 until 8).map { index ->
            TimelineMessageEntity(
                id = "history-$index", role = "user",
                content = "history item $index\n" + filler(),
                createdAt = (index + 1).toLong(), status = "complete",
            )
        })
        launchAndWait()
        waitForText("history item 7")
        val before = lastTimelineRowBounds()
        // Small finger drag downward pulls content down within 48 dp to reveal older messages.
        composeRule.onNodeWithTag("timeline_list").performTouchInput {
            swipe(center, Offset(center.x, center.y + 30f), 300)
        }
        composeRule.waitForIdle()
        SystemClock.sleep(500)
        composeRule.waitForIdle()
        val after = lastTimelineRowBounds()
        captureTimeline("timeline-small-drag.png", "before=$before after=$after")
        assertTrue("list rests above end: before=$before after=$after", after.top > before.top + 10f)

        // Streaming/new rows must not pull a released list back to the bottom.
        val row7Top = rowTextTop("history item 7")
        appendRow(TimelineMessageEntity("history-8", "user", "history item 8", 9, "complete"))
        SystemClock.sleep(500)
        composeRule.waitForIdle()
        assertEquals(
            "released list must not be pulled back by a new row",
            row7Top,
            rowTextTop("history item 7"),
            1f,
        )
        // Dragging back toward the bottom re-latches follow for later rows.
        composeRule.onNodeWithTag("timeline_list").performTouchInput { swipeUp() }
        composeRule.waitForIdle()
        appendRow(TimelineMessageEntity("history-9", "user", "history item 9", 10, "complete"))
        waitForText("history item 9")
    }

    private fun lastTimelineRowBounds() =
        composeRule.onAllNodesWithTag("timeline_user", useUnmergedTree = true)
            .fetchSemanticsNodes().maxByOrNull { it.boundsInRoot.top }!!.boundsInRoot

    private fun rowTextTop(text: String): Float =
        composeRule.onAllNodesWithText(text, substring = true, useUnmergedTree = true)
            .fetchSemanticsNodes().minByOrNull { it.boundsInRoot.top }!!.boundsInRoot.top

    private fun captureTimeline(name: String, note: String) {
        composeRule.waitForIdle()
        SystemClock.sleep(350)
        InstrumentationRegistry.getInstrumentation().waitForIdleSync()
        val bitmap = InstrumentationRegistry.getInstrumentation().uiAutomation.takeScreenshot()
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val dir = File(context.getExternalFilesDir(null) ?: context.filesDir, "screenshots")
        dir.mkdirs()
        FileOutputStream(File(dir, name)).use { it -> bitmap.compress(Bitmap.CompressFormat.PNG, 100, it) }
        File(dir, "timeline-small-drag.txt").writeText(note + "\n")
    }

    @Test
    fun workerCompletionNoticeIsVisibleAndChatTextIsSelectable() {
        reset()
        seedTimeline(
            listOf(
                TimelineMessageEntity(
                    id = "u-select",
                    role = "user",
                    content = "Selectable user question",
                    createdAt = 1,
                    status = "complete",
                ),
                TimelineMessageEntity(
                    id = "ack:worker_done:w1:0:idle",
                    role = "event",
                    kind = "worker_event",
                    content = "Builder",
                    createdAt = 2,
                    status = "complete",
                    refId = "w1",
                ),
                TimelineMessageEntity(
                    id = "a-select",
                    role = "assistant",
                    content = "Selectable **answer** text",
                    createdAt = 3,
                    status = "complete",
                ),
            ),
        )
        launchAndWait()

        waitForText("Received worker completion: Builder")
        composeRule.onNodeWithText("Received worker completion: Builder").assertIsDisplayed()

        // Compose rows select through the shared selection container.
        val bubble = composeRule.onNodeWithText("Selectable user question")
        bubble.performTouchInput { longClick() }
        composeRule.waitForIdle()
        bubble.assert(SemanticsMatcher.keyIsDefined(SemanticsProperties.TextSelectionRange))

        // The Markwon TextView is natively selectable and keeps links clickable.
        val markdown = "Selectable **answer** text"
        composeRule.waitUntil(10_000) { findMarkdownTextView(markdown) != null }
        val textView = requireNotNull(findMarkdownTextView(markdown))
        assertTrue("markdown TextView must be natively selectable", textView.isTextSelectable)
        assertTrue(
            "markdown TextView must keep link taps working",
            textView.movementMethod is LinkMovementMethod,
        )
    }

    private fun assertActivityInsideAssistantTimelineRow() {
        val activity = composeRule.onNodeWithTag("assistant_activity").fetchSemanticsNode()
        val ancestorTags = generateSequence(activity) { it.parent }
            .mapNotNull { it.config.getOrNull(SemanticsProperties.TestTag) }
            .toList()
        assertTrue(
            "activity must be attached to its current assistant reply",
            "timeline_assistant" in ancestorTags,
        )
        assertTrue("assistant activity must remain in the timeline", "timeline_list" in ancestorTags)
    }

    private fun waitForTag(tag: String) {
        composeRule.waitUntil(10_000) {
            composeRule.onAllNodesWithTag(tag).fetchSemanticsNodes().isNotEmpty()
        }
        composeRule.waitForIdle()
    }

    private fun waitForMarkdown(markdown: String) {
        composeRule.waitUntil(10_000) { findMarkdownTextView(markdown) != null }
        composeRule.waitForIdle()
    }

    private fun findMarkdownTextView(markdown: String): TextView? {
        val found = AtomicReference<TextView?>()
        val current = requireNotNull(scenario)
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

    private fun filler(): String =
        "This paragraph keeps the row tall so a single swipe leaves the end of the timeline."

    private fun reset(kimi: DirectorGateway = GatedTimelineKimiGateway()) {
        assertTrue(runBlocking { app.container.resetForTests(FakeUiNodeGateway(), kimi) })
        runBlocking { app.container.stores!!.settings.saveApiKey("test-key") }
    }

    private fun seedTimeline(rows: List<TimelineMessageEntity>) {
        runBlocking {
            val dao = app.container.stores!!.database.timelineDao()
            rows.forEach { dao.upsert(it) }
        }
    }

    private fun appendRow(row: TimelineMessageEntity) {
        runBlocking { app.container.stores!!.database.timelineDao().upsert(row) }
    }

    private fun launchAndWait() {
        val launched = ActivityScenario.launch(MainActivity::class.java)
        scenario = launched
        launched.onActivity { activity ->
            activity.window.clearFlags(WindowManager.LayoutParams.FLAG_SECURE)
            viewModel = ViewModelProvider(activity)[CollabViewModel::class.java]
        }
        CollabTestSupport.waitFor("ui loaded") { !viewModel.uiState.value.loading }
        composeRule.waitForIdle()
    }

    private fun waitForText(text: String) {
        composeRule.waitUntil(10_000) {
            composeRule.onAllNodesWithText(text, substring = true, useUnmergedTree = true)
                .fetchSemanticsNodes().isNotEmpty()
        }
        composeRule.waitForIdle()
    }

    private class PhaseTimelineKimiGateway : DirectorGateway {
        val streamStarted = CompletableDeferred<Unit>()
        val emitContent = CompletableDeferred<Unit>()
        val finishFirstRound = CompletableDeferred<Unit>()
        val toolStarted = CompletableDeferred<Unit>()
        val releaseTool = CompletableDeferred<Unit>()
        private val streamCalls = AtomicInteger(0)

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
            return when (streamCalls.getAndIncrement()) {
                0 -> {
                    streamStarted.complete(Unit)
                    emitContent.await()
                    onDelta(ModelDelta(content = "Partial"))
                    finishFirstRound.await()
                    ModelCompletion(
                        content = "Partial",
                        reasoning = "Call the phase probe",
                        toolCalls = listOf(
                            ModelToolCall(
                                "phase_tool",
                                "web",
                                """{"action":"search","query":"phase"}""",
                            ),
                        ),
                        usage = null,
                        finishReason = "tool_calls",
                    )
                }
                else -> {
                    onDelta(ModelDelta(content = "Latest answer"))
                    ModelCompletion(
                        content = "Latest answer",
                        reasoning = null,
                        toolCalls = emptyList(),
                        usage = null,
                        finishReason = "stop",
                    )
                }
            }
        }

        override suspend fun webSearch(
            providerId: String,
            apiKey: String,
            query: String,
            count: Int,
            needContent: Boolean,
        ): String {
            toolStarted.complete(Unit)
            releaseTool.await()
            return """{"search_results":[]}"""
        }

        override suspend fun fetch(providerId: String, apiKey: String, url: String): String = """{"content":""}"""
        override suspend fun testApiKey(providerId: String, apiKey: String, sessionId: String) = Unit
    }

    private class GatedTimelineKimiGateway : DirectorGateway {
        val started = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()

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
            started.complete(Unit)
            release.await()
            return ModelCompletion(
                content = "Done",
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
}
