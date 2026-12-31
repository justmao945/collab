package app.collab

import android.graphics.Bitmap
import android.os.SystemClock
import android.view.WindowManager
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createEmptyComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithTag
import androidx.lifecycle.ViewModelProvider
import androidx.test.core.app.ActivityScenario
import androidx.test.platform.app.InstrumentationRegistry
import java.io.File
import java.io.FileOutputStream
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule

abstract class ChildAgentComposeTestBase {
    @get:Rule
    val composeRule = createEmptyComposeRule()

    protected lateinit var app: CollabApplication
    protected var scenario: ActivityScenario<MainActivity>? = null

    protected fun runOnMain(block: () -> Unit) {
        scenario?.onActivity { block() } ?: block()
    }

    protected fun closeScenario() {
        runCatching { scenario?.close() }
        scenario = null
    }

    protected fun bounds(tag: String) =
        composeRule.onNodeWithTag(tag, useUnmergedTree = true).fetchSemanticsNode().boundsInRoot

    protected fun fits(child: Rect, parent: Rect) =
        child.left >= parent.left - 1f && child.right <= parent.right + 1f &&
            child.top >= parent.top - 1f && child.bottom <= parent.bottom + 1f

    protected fun assertInside(childTag: String, parentTag: String) =
        assertTrue("$childTag fits inside $parentTag", fits(bounds(childTag), bounds(parentTag)))

    protected fun assertNoTag(tag: String) =
        assertTrue(tag, composeRule.onAllNodesWithTag(tag, useUnmergedTree = true).fetchSemanticsNodes().isEmpty())

    protected fun assertSummaryChips(tierId: String, chips: List<String>) {
        val rowTag = "child_agent_group_tier_summary_$tierId"
        waitForTag(rowTag)
        chips.forEach { chip ->
            composeRule.onNode(
                hasText(chip) and hasAnyAncestor(hasTestTag(rowTag)),
                useUnmergedTree = true,
            ).assertExists()
        }
    }

    protected fun waitForTag(tag: String) {
        composeRule.waitUntil(10_000) {
            composeRule.onAllNodesWithTag(tag, useUnmergedTree = true).fetchSemanticsNodes().isNotEmpty()
        }
        composeRule.waitForIdle()
    }

    protected fun waitForText(text: String, substring: Boolean = false) {
        composeRule.waitUntil(10_000) {
            composeRule.onAllNodesWithText(text, substring = substring, useUnmergedTree = true)
                .fetchSemanticsNodes().isNotEmpty()
        }
        composeRule.waitForIdle()
    }
}

abstract class ChildAgentScreenshotTestBase : ChildAgentComposeTestBase() {
    protected lateinit var viewModel: CollabViewModel
    protected val prefix: String
        get() = InstrumentationRegistry.getArguments().getString("screenshotPrefix") ?: "shot"

    @Before
    fun setUp() {
        app = CollabTestSupport.app()
        CollabTestSupport.grantPermissions()
        shell("input keyevent KEYCODE_WAKEUP")
        shell("wm dismiss-keyguard")
    }

    @After
    fun tearDown() {
        closeScenario()
        runCatching { CollabTestSupport.setNightMode("no") }
        runCatching { shell("wm size reset") }
        runCatching {
            shell("cmd locale set-app-locales ${CollabTestSupport.PACKAGE_NAME} --locales en-US")
        }
        runCatching { runBlocking { app.container.closeForTests() } }
    }

    protected fun launchAndWait(expectAgents: Int) {
        val launched = ActivityScenario.launch(MainActivity::class.java)
        scenario = launched
        launched.onActivity { activity ->
            activity.window.clearFlags(WindowManager.LayoutParams.FLAG_SECURE)
            viewModel = ViewModelProvider(activity)[CollabViewModel::class.java]
        }
        CollabTestSupport.waitFor("ui loaded with catalog") {
            val state = viewModel.uiState.value
            !state.loading && state.pairedNodes.isNotEmpty() && state.agents.size >= expectAgents
        }
        composeRule.waitForIdle()
    }

    protected fun assertChips(tierId: String, chips: List<String>, cardTag: String) {
        val rowTag = "child_agent_group_tier_summary_$tierId"
        waitForTag(rowTag)
        val row = bounds(rowTag)
        assertTrue("$rowTag stays on one line", row.height <= dp(30f))
        assertTrue("$rowTag fits inside card", fits(row, bounds(cardTag)))
        chips.forEach { chip ->
            val chipBounds = composeRule.onNode(
                hasText(chip) and hasAnyAncestor(hasTestTag(rowTag)),
                useUnmergedTree = true,
            ).fetchSemanticsNode().boundsInRoot
            assertTrue("$chip fits in $rowTag", fits(chipBounds, row))
            assertTrue("$chip stays single line", chipBounds.height <= dp(24f))
        }
    }

    protected fun dp(value: Float): Float =
        value * InstrumentationRegistry.getInstrumentation().targetContext.resources.displayMetrics.density

    protected fun unmerged(tag: String) = composeRule.onNodeWithTag(tag, useUnmergedTree = true)

    protected fun recordBanner(text: String) {
        composeRule.waitForIdle()
        val dir = screenshotDir()
        dir.mkdirs()
        File(dir, "${prefix}_child-agents-layout.txt").appendText(text + "\n")
    }

    protected fun capture(name: String) {
        composeRule.waitForIdle()
        SystemClock.sleep(350)
        InstrumentationRegistry.getInstrumentation().waitForIdleSync()
        val bitmap = InstrumentationRegistry.getInstrumentation().uiAutomation.takeScreenshot()
        val dir = screenshotDir().apply { mkdirs() }
        val file = File(dir, "${prefix}_$name")
        FileOutputStream(file).use { out ->
            bitmap.compress(Bitmap.CompressFormat.PNG, 100, out)
        }
    }

    protected fun screenshotDir(): File {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        return File(context.getExternalFilesDir(null) ?: context.filesDir, "screenshots")
    }

    protected fun setLocale(tag: String) {
        val locale = if (tag == "zh-CN") "zh-CN" else "en-US"
        shell("cmd locale set-app-locales ${CollabTestSupport.PACKAGE_NAME} --locales $locale")
        CollabTestSupport.waitFor("app locale $locale") {
            shell("cmd locale get-app-locales ${CollabTestSupport.PACKAGE_NAME}").contains(locale)
        }
        SystemClock.sleep(500)
    }

    protected fun shell(command: String): String = CollabTestSupport.shell(command)
}
