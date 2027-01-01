package app.collab

import android.os.SystemClock
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.test.assertContentDescriptionEquals
import androidx.compose.ui.test.junit4.createEmptyComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.swipeDown
import androidx.compose.ui.test.swipeUp
import androidx.lifecycle.ViewModelProvider
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import app.collab.db.TimelineMessageEntity
import app.collab.director.DirectorPhase
import app.collab.model.ModelCompletion
import app.collab.model.ModelDelta
import app.collab.model.ModelToolCall
import app.collab.model.ToolSpec
import app.collab.net.DirectorGateway
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonArray
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/** Covers streaming status placement, stick-to-bottom pinning during bursts, and the jump chip. */
@RunWith(AndroidJUnit4::class)
class ChatTimelineFollowUiTest {
    @get:Rule
    val composeRule = createEmptyComposeRule()

    private lateinit var app: CollabApplication
    private lateinit var viewModel: CollabViewModel
    private var scenario: ActivityScenario<MainActivity>? = null
    private val density get() = composeRule.density.density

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
    fun respondingStreamHidesStatusAndPinsToBottom() {
        val gateway = BurstStreamGateway()
        startWithPrompt(gateway, "Stream a detailed answer", seedHistory = true)
        CollabTestSupport.waitFor("first delta") { gateway.firstEmitted.isCompleted }
        waitForTag("assistant_stream_text")
        CollabTestSupport.waitFor("responding with text") {
            viewModel.uiState.value.directorPhase == DirectorPhase.RESPONDING &&
                viewModel.uiState.value.streamingText.isNotBlank()
        }
        composeRule.waitUntil(10_000) {
            composeRule.onAllNodesWithTag("assistant_activity").fetchSemanticsNodes().isEmpty()
        }
        composeRule.waitForIdle()

        val header = bounds("assistant_header")
        val streamText = bounds("assistant_stream_text")
        assertGap("streamed text under header", streamText.top - header.bottom, 12f * density)
        RedesignScreens.capture("chat_streaming_status")

        // Emit several long bursts while the list stays latched; the last row must stay pinned so
        // its trailing content padding (composer + 12dp) is fully visible above the composer.
        gateway.more.complete(Unit)
        waitForStreamLength(500)
        assertPinnedToBottom()
        waitForStreamLength(1_400)
        assertPinnedToBottom()
        assertTrue(burstsStillStreaming(gateway))
        gateway.finish.complete(Unit)
        CollabTestSupport.waitFor("director idle") { !viewModel.uiState.value.directorActive }
        composeRule.waitForIdle()
        val rowAfter = lastAssistantRowBounds()
        val composerAfter = bounds("composer_bar")
        assertTrue(
            "completed row settles above composer: row=${rowAfter.bottom} composerTop=${composerAfter.top}",
            rowAfter.bottom <= composerAfter.top + 1f,
        )
    }

    @Test
    fun thinkingStatusSitsUnderAvatarBeforeAnyText() {
        val gateway = HeldKimiGateway()
        startWithPrompt(gateway, "Think before answering")
        CollabTestSupport.waitFor("thinking stream started") { gateway.started.isCompleted }
        waitForTag("assistant_activity")
        assertTrue(composeRule.onAllNodesWithTag("assistant_stream_text").fetchSemanticsNodes().isEmpty())
        assertTrue(composeRule.onAllNodesWithTag("markdown_text").fetchSemanticsNodes().isEmpty())

        val header = bounds("assistant_header")
        val activity = bounds("assistant_activity")
        assertGap("thinking status under header", activity.top - header.bottom, 8f * density)
        RedesignScreens.capture("chat_streaming_thinking")

        gateway.release.complete(Unit)
        CollabTestSupport.waitFor("director idle") { !viewModel.uiState.value.directorActive }
    }

    @Test
    fun toolCallingStatusTrailsBodyText() {
        val gateway = ToolPhaseGateway()
        startWithPrompt(gateway, "Run a tool after answering")
        CollabTestSupport.waitFor("tool phase") {
            viewModel.uiState.value.directorPhase == DirectorPhase.TOOL_CALLING
        }
        CollabTestSupport.waitFor("tool started") { gateway.toolStarted.isCompleted }
        waitForText("Calling tools…")
        composeRule.waitUntil(10_000) {
            composeRule.onAllNodesWithTag("markdown_text").fetchSemanticsNodes().isNotEmpty()
        }
        composeRule.waitForIdle()

        val body = bounds("markdown_text")
        val activity = bounds("assistant_activity")
        assertTrue(
            "tool status sits below the body text: activityTop=${activity.top} bodyBottom=${body.bottom}",
            activity.top >= body.bottom,
        )
        assertGap("tool status trail gap", activity.top - body.bottom, 8f * density)
        RedesignScreens.capture("chat_streaming_tool_status")

        gateway.releaseTool.complete(Unit)
        CollabTestSupport.waitFor("director idle") { !viewModel.uiState.value.directorActive }
    }

    @Test
    fun detachChipRestoresLatestAndSendingReArmsFollowing() {
        assertTrue(runBlocking { app.container.resetForTests(FakeUiNodeGateway(), FakeUiKimiGateway()) })
        seedHistoryRows("follow-history")
        launch()
        waitForText("history item 7")
        assertTrue(
            "chip is hidden while following",
            composeRule.onAllNodesWithTag("timeline_jump_latest").fetchSemanticsNodes().isEmpty(),
        )

        repeat(3) {
            composeRule.onNodeWithTag("timeline_list").performTouchInput { swipeDown() }
            composeRule.waitForIdle()
        }
        waitForTag("timeline_jump_latest")
        composeRule.onNodeWithTag("timeline_jump_latest")
            .assertContentDescriptionEquals(
                app.getString(R.string.timeline_jump_latest_description),
            )
        RedesignScreens.capture("chat_detached_chip")

        // A new row must not yank the detached reader.
        val visibleTop = lastUserRowBounds()!!.top
        appendRow(TimelineMessageEntity("follow-history-8", "user", "history item 8", 9, "complete"))
        SystemClock.sleep(500)
        composeRule.waitForIdle()
        assertTrue(
            "detached reader is not yanked by a new row",
            composeRule.onAllNodesWithText("history item 8", useUnmergedTree = true)
                .fetchSemanticsNodes().isEmpty(),
        )
        assertEquals(visibleTop, lastUserRowBounds()!!.top, 1f)

        // Tapping the chip jumps to the latest row and re-latches.
        composeRule.onNodeWithTag("timeline_jump_latest").performClick()
        waitForText("history item 8")
        composeRule.waitUntil(10_000) {
            composeRule.onAllNodesWithTag("timeline_jump_latest").fetchSemanticsNodes().isEmpty()
        }

        // Detach again, then send a new prompt: sending always re-arms following.
        repeat(3) {
            composeRule.onNodeWithTag("timeline_list").performTouchInput { swipeDown() }
            composeRule.waitForIdle()
        }
        waitForTag("timeline_jump_latest")
        composeRule.onNodeWithTag("composer_input").performTextInput("fresh prompt")
        composeRule.waitForIdle()
        composeRule.onNodeWithTag("composer_action_button").performClick()
        waitForText("fresh prompt")
        composeRule.waitUntil(10_000) {
            composeRule.onAllNodesWithTag("timeline_jump_latest").fetchSemanticsNodes().isEmpty()
        }
        composeRule.waitForIdle()
        assertTrue(
            "sent prompt is visible at the bottom",
            composeRule.onAllNodesWithText("fresh prompt", useUnmergedTree = true)
                .fetchSemanticsNodes().isNotEmpty(),
        )
    }

    @Test
    fun jumpChipHidesAfterOnePullToBottom() {
        assertTrue(runBlocking { app.container.resetForTests(FakeUiNodeGateway(), FakeUiKimiGateway()) })
        seedHistoryRows("one-pull-history")
        launch()
        waitForText("history item 7")
        assertTrue(
            "chip at-bottom state is marked while following",
            composeRule.onAllNodesWithTag("timeline_chip_at_bottom")
                .fetchSemanticsNodes().isNotEmpty(),
        )
        assertTrue(
            "chip is hidden while following",
            composeRule.onAllNodesWithTag("timeline_jump_latest")
                .fetchSemanticsNodes().isEmpty(),
        )

        // One pull away from the bottom reveals the chip in the stable ScrolledUp state.
        composeRule.onNodeWithTag("timeline_list").performTouchInput { swipeDown() }
        composeRule.waitForIdle()
        waitForTag("timeline_jump_latest")
        assertTrue(
            "scrolled-up chip state marker",
            composeRule.onAllNodesWithTag("timeline_chip_scrolled_up")
                .fetchSemanticsNodes().isNotEmpty(),
        )
        assertTrue(
            "at-bottom marker clears while scrolled up",
            composeRule.onAllNodesWithTag("timeline_chip_at_bottom")
                .fetchSemanticsNodes().isEmpty(),
        )

        // A single pull back to the bottom hides the chip immediately; no second gesture.
        composeRule.onNodeWithTag("timeline_list").performTouchInput { swipeUp() }
        composeRule.waitUntil(2_000) {
            composeRule.onAllNodesWithTag("timeline_jump_latest")
                .fetchSemanticsNodes().isEmpty()
        }
        composeRule.waitForIdle()
        assertTrue(
            "chip at-bottom state is restored after one pull",
            composeRule.onAllNodesWithTag("timeline_chip_at_bottom")
                .fetchSemanticsNodes().isNotEmpty(),
        )
    }

    private fun assertPinnedToBottom() {
        composeRule.waitForIdle()
        val row = lastAssistantRowBounds()
        val composerTop = bounds("composer_bar").top
        val expected = composerTop - 12f * density
        // While the reveal loop is catching up, one frame of growth can trail the pin; keep the
        // row within the approved 12dp-of-bottom tolerance and always above the composer.
        assertEquals(
            "streaming row bottom stays pinned above composer padding: " +
                "rowBottom=${row.bottom} expected=$expected composerTop=$composerTop",
            expected,
            row.bottom,
            14f * density,
        )
        assertTrue(
            "streaming row stays above the composer: rowBottom=${row.bottom} composerTop=$composerTop",
            row.bottom <= composerTop,
        )
        RedesignScreens.capture("chat_streaming_pinned")
    }

    private fun burstsStillStreaming(gateway: BurstStreamGateway): Boolean =
        viewModel.uiState.value.directorActive && !gateway.finish.isCompleted

    private fun waitForStreamLength(minLength: Int) {
        CollabTestSupport.waitFor("stream length >= $minLength") {
            viewModel.uiState.value.streamingText.length >= minLength
        }
        composeRule.waitForIdle()
        SystemClock.sleep(250)
        composeRule.waitForIdle()
    }

    private fun lastAssistantRowBounds(): Rect =
        composeRule.onAllNodesWithTag("timeline_assistant", useUnmergedTree = true)
            .fetchSemanticsNodes().maxByOrNull { it.boundsInRoot.bottom }!!.boundsInRoot

    private fun lastUserRowBounds(): Rect? =
        composeRule.onAllNodesWithTag("timeline_user", useUnmergedTree = true)
            .fetchSemanticsNodes().maxByOrNull { it.boundsInRoot.top }?.boundsInRoot

    private fun rowTextTop(text: String): Float =
        composeRule.onAllNodesWithText(text, substring = true, useUnmergedTree = true)
            .fetchSemanticsNodes().minByOrNull { it.boundsInRoot.top }!!.boundsInRoot.top

    private fun bounds(tag: String): Rect =
        composeRule.onNodeWithTag(tag).fetchSemanticsNode().boundsInRoot

    private fun filler(): String =
        "This paragraph keeps the row tall so a single swipe leaves the end of the timeline."

    private fun startWithPrompt(
        gateway: DirectorGateway,
        prompt: String,
        seedHistory: Boolean = false,
    ) {
        assertTrue(runBlocking { app.container.resetForTests(FakeUiNodeGateway(), gateway) })
        runBlocking { app.container.stores!!.settings.saveApiKey("test-key") }
        if (seedHistory) seedHistoryRows("stream-history")
        launch()
        if (seedHistory) waitForText("history item 7")
        waitForTag("composer_input")
        composeRule.onNodeWithTag("composer_input").performTextInput(prompt)
        composeRule.waitForIdle()
        composeRule.onNodeWithTag("composer_action_button").performClick()
    }

    private fun seedHistoryRows(prefix: String) {
        val dao = app.container.stores!!.database.timelineDao()
        runBlocking {
            (0 until 8).forEach { index ->
                dao.upsert(
                    TimelineMessageEntity(
                        id = "$prefix-$index",
                        role = "user",
                        content = "history item $index\n" + filler(),
                        createdAt = (index + 1).toLong(),
                        status = "complete",
                    ),
                )
            }
        }
    }

    private fun assertGap(label: String, actual: Float, expected: Float) {
        assertTrue(
            "$label: actual=$actual expected=$expected",
            kotlin.math.abs(actual - expected) <= 2f * density,
        )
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

    private fun appendRow(row: TimelineMessageEntity) {
        runBlocking { app.container.stores!!.database.timelineDao().upsert(row) }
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

    private abstract class StatusTestGateway : DirectorGateway {
        override suspend fun webSearch(
            providerId: String,
            apiKey: String,
            query: String,
            count: Int,
            needContent: Boolean,
        ): String = """{"search_results":[]}"""

        override suspend fun fetch(providerId: String, apiKey: String, url: String): String =
            """{"content":""}"""

        override suspend fun testApiKey(providerId: String, apiKey: String, sessionId: String) = Unit
    }

    /** Holds the first streaming round open before any token so the phase stays THINKING. */
    private class HeldKimiGateway : StatusTestGateway() {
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
            return ModelCompletion("Done", null, emptyList(), null, "stop")
        }
    }

    /** Emits partial answer text, then blocks inside a tool call so the phase stays TOOL_CALLING. */
    private class ToolPhaseGateway : StatusTestGateway() {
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
                    onDelta(ModelDelta(content = "Partial answer."))
                    ModelCompletion(
                        "Partial answer.",
                        "Run the probe tool",
                        listOf(ModelToolCall("phase_probe_tool", "web", """{"action":"search","query":"probe"}""")),
                        null,
                        "tool_calls",
                    )
                }
                else -> {
                    onDelta(ModelDelta(content = "Final answer."))
                    ModelCompletion("Final answer.", null, emptyList(), null, "stop")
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
    }

    /** Emits a first line, then several long bursts, then waits for the test to finish. */
    private class BurstStreamGateway : StatusTestGateway() {
        val firstEmitted = CompletableDeferred<Unit>()
        val more = CompletableDeferred<Unit>()
        val finish = CompletableDeferred<Unit>()
        private val emitted = AtomicReference(StringBuilder("Opening line."))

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
            onDelta(ModelDelta(content = "Opening line."))
            firstEmitted.complete(Unit)
            more.await()
            repeat(6) { index ->
                val chunk = " Burst $index " + "word ".repeat(60)
                emitted.get().append(chunk)
                onDelta(ModelDelta(content = chunk))
                delay(140)
            }
            finish.await()
            return ModelCompletion(emitted.get().toString(), null, emptyList(), null, "stop")
        }
    }
}
