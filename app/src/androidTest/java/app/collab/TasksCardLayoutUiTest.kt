package app.collab

import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.test.junit4.createEmptyComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.lifecycle.ViewModelProvider
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import app.collab.model.WorkerSummary
import app.collab.model.WorkerUsage
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/** Verifies the redesigned Tasks-screen worker card layout over a translucent wallpaper surface. */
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
    fun workerCardsUseFullWidthRowsAndRightAlignedMetrics() {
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
        val title = composeRule.onNodeWithText("Sync web assets and rebuild desktop preview", useUnmergedTree = true)
            .fetchSemanticsNode().boundsInRoot
        val meta = boundsTag("worker_card_meta_w1")
        val activity = boundsTag("worker_card_activity_w1")
        val metrics = composeRule.onAllNodesWithTag("worker_card_metrics", useUnmergedTree = true)
            .fetchSemanticsNodes()
            .first { it.boundsInRoot.top >= card.top && it.boundsInRoot.bottom <= card.bottom }
            .boundsInRoot
        val density = composeRule.density.density

        assertTrue("open touch target >=48dp: ${open.height}", open.height >= 48f * density - 1f)
        assertTrue(
            "meta row is not indented next to the 32dp icon: metaLeft=${meta.left} titleLeft=${title.left}",
            title.left - meta.left >= 30f * density,
        )
        assertTrue("title sits above meta: ${title.top} vs ${meta.top}", title.top < meta.top)
        assertTrue("activity sits below meta and above bottom row", meta.bottom <= activity.top && activity.top < metrics.top)
        assertTrue(
            "metrics right-aligned to card edge: cardRight=${card.right} metricsRight=${metrics.right}",
            card.right - metrics.right < 22f * density,
        )
        val historyCard = boundsTag("worker_card_w2")
        assertTrue(
            "history card omits redundant phase chip or keeps status pill cleanly; history bottom uses metrics",
            historyCard.height < card.height,
        )
        RedesignScreens.capture("tasks_cards_translucent_dark")
    }

    private fun boundsTag(tag: String): Rect = composeRule
        .onNodeWithTag(tag, useUnmergedTree = true)
        .fetchSemanticsNode().boundsInRoot
}
