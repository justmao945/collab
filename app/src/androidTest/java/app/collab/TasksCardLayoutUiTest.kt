package app.collab

import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.junit4.createEmptyComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import app.collab.model.WorkerSummary
import app.collab.model.WorkerUsage
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import androidx.lifecycle.ViewModelProvider

/** Verifies Tasks uses the plain opaque background and original solid card layout over wallpaper. */
@RunWith(AndroidJUnit4::class)
class TasksCardLayoutUiTest {
    @get:Rule
    val composeRule = createEmptyComposeRule()

    private var scenario: ActivityScenario<MainActivity>? = null

    @After
    fun tearDown() {
        runCatching { scenario?.close() }
        scenario = null
        runCatching { CollabTestSupport.setNightMode("no") }
        runCatching { runBlocking { CollabTestSupport.app().container.closeForTests() } }
    }

    @Test
    fun tasksScreenUsesOpaqueBackgroundAndOriginalSolidCards() {
        CollabTestSupport.grantPermissions()
        CollabTestSupport.setNightMode("yes")
        val running = WorkerSummary(
            id = "w1",
            name = "Good Worker",
            title = "Sync web assets and rebuild desktop preview",
            projectId = "proj",
            projectName = "Craft",
            profileId = "good",
            profileName = "Good Worker",
            modelName = "DeepSeek V4.1 Flash",
            tier = "good",
            status = "running",
            phase = "working",
            currentActivity = "正在同步网页资源并运行打包校验",
            startedAt = System.currentTimeMillis() - 65_000L,
            usage = WorkerUsage(outputTokensPerSecond = 28.0),
        )
        val idle = running.copy(
            id = "w2",
            title = "Verify rebrand APK assets and aapt labels",
            status = "idle",
            phase = null,
            currentActivity = "",
            modelName = "Kimi K3.1 Pro",
            tier = "slow",
            profileId = "slow",
            usage = WorkerUsage(outputTokensPerSecond = 31.0),
            elapsedMs = 96_000L,
        )
        val gateway = FakeUiNodeGateway().apply { workers = listOf(running, idle) }
        val app = CollabTestSupport.app()
        runBlocking {
            assertTrue(app.container.resetForTests(gateway, FakeUiKimiGateway()))
            app.container.stores!!.cache.savePaired(CollabTestSupport.pairedNode())
            app.container.stores!!.settings.setWallpaper("aurora")
        }

        val launched = ActivityScenario.launch(MainActivity::class.java)
        scenario = launched
        lateinit var vm: CollabViewModel
        launched.onActivity { activity ->
            activity.window.clearFlags(android.view.WindowManager.LayoutParams.FLAG_SECURE)
            vm = ViewModelProvider(activity)[CollabViewModel::class.java]
        }
        composeRule.waitForIdle()
        CollabTestSupport.waitFor("ui loaded") { !vm.uiState.value.loading }
        CollabTestSupport.waitFor("workers loaded") { vm.uiState.value.workers.size == 2 }
        composeRule.waitForIdle()
        launched.onActivity { vm.navigate(AppRoute.Tasks) }
        composeRule.waitUntil(10_000) {
            composeRule.onAllNodesWithTag("worker_card_w1").fetchSemanticsNodes().isNotEmpty() &&
                composeRule.onAllNodesWithTag("worker_card_w2").fetchSemanticsNodes().isNotEmpty()
        }
        composeRule.waitForIdle()
        InstrumentationRegistry.getInstrumentation().waitForIdleSync()

        val card = boundsTag("worker_card_w1")
        val open = boundsTag("worker_card_open_w1")
        val meta = boundsTag("worker_card_meta_w1")
        val title = composeRule.onNodeWithText("Sync web assets and rebuild desktop preview", useUnmergedTree = true)
            .fetchSemanticsNode().boundsInRoot
        val density = composeRule.density.density

        assertTrue("open touch target >=48dp: ${open.height}", open.height >= 48f * density - 1f)
        assertTrue("title above meta: ${title.top} vs ${meta.top}", title.top < meta.top)
        // Chat-aligned 3-row card: row 1 has a 32dp icon before the title, while the summary/meta row
        // below starts at the column's left padding (not indented past the icon like the old card).
        assertTrue(
            "title shifted right of 32dp icon: titleLeft=${title.left} cardLeft=${card.left}",
            title.left - card.left >= 48f * density,
        )
        val metaRow = boundsTag("worker_card_meta_row_w1")
        assertTrue(
            "summary row starts at column left edge like chat task card: metaRowLeft=${metaRow.left} titleLeft=${title.left}",
            metaRow.left < title.left && metaRow.left - card.left <= 17f * density,
        )
        val metrics = composeRule.onAllNodesWithTag("worker_card_metrics", useUnmergedTree = true)[0]
            .fetchSemanticsNode().boundsInRoot
        assertTrue(
            "metrics right-aligned below meta on tier/phase chip row like chat task card",
            metrics.right <= card.right && metrics.top >= metaRow.top,
        )
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val tabTexts = composeRule.onNodeWithTag("tasks_mode_tasks")
            .fetchSemanticsNode().config[SemanticsProperties.Text].map { it.text }
        assertEquals(
            listOf(context.getString(R.string.tasks_tab_tasks)),
            tabTexts,
        )

        // Pixel just outside the card's left edge must be the exact opaque theme background (0xFF0E1015),
        // proving the aurora wallpaper and translucent chat surface do not show through Tasks.
        val bitmap = InstrumentationRegistry.getInstrumentation().uiAutomation.takeScreenshot()
        try {
            val sampleX = 4
            val sampleY = (card.top + card.height / 2f).toInt().coerceIn(1, bitmap.height - 1)
            assertEquals(
                "Tasks background must be opaque theme background, not wallpaper/translucent",
                0xFF0E1015.toInt(),
                bitmap.getPixel(sampleX, sampleY),
            )
        } finally {
            bitmap.recycle()
        }
        RedesignScreens.capture("tasks_plain_solid_dark")
    }

    private fun boundsTag(tag: String): Rect = composeRule
        .onNodeWithTag(tag, useUnmergedTree = true)
        .fetchSemanticsNode().boundsInRoot
}
