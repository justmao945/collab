package app.collab

import android.os.SystemClock
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.test.junit4.createEmptyComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTextInput
import androidx.lifecycle.ViewModelProvider
import androidx.test.core.app.ActivityScenario
import androidx.test.espresso.Espresso.closeSoftKeyboard
import androidx.test.ext.junit.runners.AndroidJUnit4
import app.collab.db.TimelineMessageEntity
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/** Verifies the soft keyboard shrinks the chat viewport while the wallpaper stays full-bleed. */
@RunWith(AndroidJUnit4::class)
class ChatImeResizeUiTest {
    @get:Rule
    val composeRule = createEmptyComposeRule()

    private lateinit var app: CollabApplication
    private lateinit var viewModel: CollabViewModel
    private var scenario: ActivityScenario<MainActivity>? = null

    @Before
    fun setUp() {
        app = CollabTestSupport.app()
        CollabTestSupport.grantPermissions()
        // Ensure the emulator shows the soft IME even though it reports a hardware keyboard.
        CollabTestSupport.shell("settings put secure show_ime_with_hard_keyboard 1")
        resetAndSeed()
    }

    @After
    fun tearDown() {
        runCatching { closeSoftKeyboard() }
        runCatching { scenario?.close() }
        scenario = null
        runCatching { CollabTestSupport.shell("settings put secure show_ime_with_hard_keyboard 0") }
        runCatching { CollabTestSupport.setNightMode("no") }
        runCatching { runBlocking { app.container.closeForTests() } }
    }

    @Test
    fun imeResizesTimelineAndComposerRidesKeyboardInLightTheme() {
        launch()
        waitForTag("timeline_list")
        RedesignScreens.capture("chat_ime_closed_light")
        val closedTimeline = bounds("timeline_list")
        val closedComposer = bounds("composer_bar")
        val screen = bounds("chat_screen")

        openKeyboard()
        val imePx = imeBottomPx()
        assertTrue("IME must be visible, bottom=$imePx", imePx > 100)
        val openTimeline = bounds("timeline_list")
        val openComposer = bounds("composer_bar")
        assertEquals(screen.bottom - imePx, openTimeline.bottom, 2f)
        assertEquals(screen.bottom - imePx, openComposer.bottom, 2f)
        assertTrue(
            "timeline viewport shrinks with IME: closed=$closedTimeline open=$openTimeline",
            openTimeline.height < closedTimeline.height - 100f,
        )
        assertTrue(
            "composer rides keyboard: closed=$closedComposer open=$openComposer",
            openComposer.bottom < closedComposer.bottom - 100f,
        )
        assertEquals(
            "wallpaper/background layer stays full-bleed",
            screen.bottom,
            bounds("chat_screen").bottom,
            0.5f,
        )
        RedesignScreens.capture("chat_ime_open_light")

        // A sent row settles above the composer while the keyboard stays open.
        composeRule.onNodeWithTag("composer_input").performTextInput("ime open message")
        composeRule.waitForIdle()
        composeRule.onNodeWithTag("composer_action_button").performClick()
        CollabTestSupport.waitFor("message persisted") {
            viewModel.uiState.value.timeline.any { it.content == "ime open message" }
        }
        composeRule.waitForIdle()
        composeRule.waitUntil(10_000) {
            val row = lastUserRowBounds()
            val composerTop = bounds("composer_bar").top
            row != null && row.bottom <= composerTop + 1f
        }
        val lastRow = requireNotNull(lastUserRowBounds())
        val composerTop = bounds("composer_bar").top
        assertTrue(
            "last row ends above the composer: row=${lastRow.bottom} composerTop=$composerTop",
            lastRow.bottom <= composerTop + 1f,
        )

        closeSoftKeyboard()
        CollabTestSupport.waitFor("IME hidden") { imeBottomPx() == 0 }
        composeRule.waitForIdle()
        val navPx = navBottomPx()
        val restored = bounds("timeline_list")
        assertEquals(screen.bottom - navPx, restored.bottom, 2f)
        assertEquals(screen.bottom - navPx, bounds("composer_bar").bottom, 2f)
    }

    @Test
    fun imeResizesTimelineAndComposerInDarkTheme() {
        CollabTestSupport.setNightMode("yes")
        launch()
        waitForTag("timeline_list")
        RedesignScreens.capture("chat_ime_closed_dark")
        val screen = bounds("chat_screen")
        val closedComposer = bounds("composer_bar")
        openKeyboard()
        val imePx = imeBottomPx()
        assertTrue("IME must be visible, bottom=$imePx", imePx > 100)
        assertEquals(screen.bottom - imePx, bounds("timeline_list").bottom, 2f)
        assertEquals(screen.bottom - imePx, bounds("composer_bar").bottom, 2f)
        assertTrue(bounds("composer_bar").bottom < closedComposer.bottom - 100f)
        RedesignScreens.capture("chat_ime_open_dark")
    }

    private fun resetAndSeed() {
        assertTrue(
            runBlocking { app.container.resetForTests(FakeUiNodeGateway(), FakeUiKimiGateway()) },
        )
        runBlocking {
            app.container.stores!!.settings.saveApiKey("test-key")
            val dao = app.container.stores!!.database.timelineDao()
            for (index in 0 until 8) {
                dao.upsert(
                    TimelineMessageEntity(
                        id = "ime-history-$index",
                        role = "user",
                        content = "History $index\nKeep this row tall enough to scroll the timeline.",
                        createdAt = (index + 1).toLong(),
                        status = "complete",
                    ),
                )
            }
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

    private fun openKeyboard() {
        composeRule.onNodeWithTag("composer_input").performClick()
        // Wait for the IME to finish animating open (a mid-animation inset is only ~48dp).
        CollabTestSupport.waitFor("IME fully visible") { imeBottomPx() >= 400 }
        SystemClock.sleep(350)
        composeRule.waitForIdle()
    }

    private fun imeBottomPx(): Int {
        var value = 0
        scenario?.onActivity { activity ->
            value = RedesignScreens.imeBottomPx(activity.window.decorView)
        }
        return value
    }

    private fun navBottomPx(): Int {
        var value = 0
        scenario?.onActivity { activity ->
            value = RedesignScreens.navigationBarBottomPx(activity.window.decorView)
        }
        return value
    }

    private fun bounds(tag: String): Rect =
        composeRule.onNodeWithTag(tag).fetchSemanticsNode().boundsInRoot

    private fun lastUserRowBounds(): Rect? =
        composeRule.onAllNodesWithTag("timeline_user", useUnmergedTree = true)
            .fetchSemanticsNodes().maxByOrNull { it.boundsInRoot.top }?.boundsInRoot

    private fun waitForTag(tag: String) {
        composeRule.waitUntil(10_000) {
            composeRule.onAllNodesWithTag(tag).fetchSemanticsNodes().isNotEmpty()
        }
        composeRule.waitForIdle()
    }

}
