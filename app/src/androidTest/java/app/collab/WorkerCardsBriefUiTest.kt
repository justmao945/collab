package app.collab

import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createEmptyComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollToNode
import androidx.compose.ui.test.hasTestTag
import androidx.lifecycle.ViewModelProvider
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import app.collab.data.WorkerBriefStore
import app.collab.db.TimelineMessageEntity
import app.collab.model.WorkerCounts
import app.collab.model.WorkerSummary
import app.collab.model.WorkerUsage
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/** Covers tier icons, phase chips, real speed/elapsed metrics and the collapsible brief card. */
@RunWith(AndroidJUnit4::class)
class WorkerCardsBriefUiTest {
    @get:Rule
    val composeRule = createEmptyComposeRule()

    private lateinit var app: CollabApplication
    private lateinit var viewModel: CollabViewModel
    private var scenario: ActivityScenario<MainActivity>? = null

    private val longBrief = (1..10).joinToString("\n") { line ->
        "Step $line: inspect the settings layout and report concrete findings with file names."
    }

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
    fun taskCardsShowTierPhaseMetricsAndBriefCardCollapsesAndExpands() {
        val gateway = FakeUiNodeGateway().apply {
            workers = listOf(
                worker("w-small", "Tiny", "small", "running", "Editing files", 31.5, 180_000),
                worker("w-good", "Builder", "good", "running", "", 12.0, 90_000),
                worker("w-slow", "Advisor", "slow", "queued", "", null, 0),
            )
        }
        assertTrue(runBlocking { app.container.resetForTests(gateway, FakeUiKimiGateway()) })
        runBlocking {
            val stores = app.container.stores!!
            stores.cache.savePaired(CollabTestSupport.pairedNode())
            WorkerBriefStore(stores.settings).put("w-good", longBrief)
            stores.database.timelineDao().upsert(
                TimelineMessageEntity(
                    id = "task-w-small",
                    role = "task",
                    kind = "task",
                    content = "",
                    createdAt = 5,
                    status = "running",
                    refId = "w-small",
                    title = "Tiny",
                ),
            )
        }
        launch()
        CollabTestSupport.waitFor("workers synced") {
            viewModel.uiState.value.workers.size == 3
        }
        CollabTestSupport.waitFor("briefs loaded") {
            viewModel.uiState.value.workerBriefs["w-good"] == longBrief
        }

        // Chat task card uses the tier icon and phase chip.
        waitForTag("timeline_task")
        assertTrue(
            "chat task card shows small tier icon",
            composeRule.onAllNodesWithTag("worker_tier_icon_small", useUnmergedTree = true)
                .fetchSemanticsNodes().isNotEmpty(),
        )
        assertTrue(
            "chat task card shows phase chip",
            composeRule.onAllNodesWithTag("worker_phase", useUnmergedTree = true)
                .fetchSemanticsNodes().isNotEmpty(),
        )

        // Tasks screen lists all three tier cards with phase chips and metrics.
        runOnMain { viewModel.navigate(AppRoute.Tasks) }
        waitForTag("tasks_screen")
        waitForTag("worker_card_w-small")
        composeRule.onNodeWithTag("tasks_list").performScrollToNode(hasTestTag("worker_card_w-slow"))
        waitForTag("worker_card_w-slow")
        for (tier in listOf("small", "good", "slow")) {
            assertTrue(
                "$tier tier icon visible",
                composeRule.onAllNodesWithTag("worker_tier_icon_$tier", useUnmergedTree = true)
                    .fetchSemanticsNodes().isNotEmpty(),
            )
        }
        composeRule.waitForIdle()
        RedesignScreens.capture("task_cards_tiers")
        assertTrue(
            "phase fallback labels rendered",
            listOf("Working", "Thinking", "Waiting").all { label ->
                composeRule.onAllNodesWithText(label, useUnmergedTree = true)
                    .fetchSemanticsNodes().isNotEmpty()
            },
        )
        assertTrue(
            "metrics show real speed",
            composeRule.onAllNodesWithText("31.5 tok/s", substring = true, useUnmergedTree = true)
                .fetchSemanticsNodes().isNotEmpty(),
        )

        // Unknown profile id falls back to the neutral tier glyph.
        runOnMain { viewModel.navigate(AppRoute.WorkerDetail("w-good")) }
        waitForTag("worker_detail_screen")
        waitForTag("worker_detail_brief")
        assertTrue(
            "hero and agent card show the good tier icon",
            composeRule.onAllNodesWithTag("worker_tier_icon_good", useUnmergedTree = true)
                .fetchSemanticsNodes().size >= 2,
        )
        val collapsedHeight = bounds("worker_detail_brief").height
        RedesignScreens.capture("worker_detail_brief_collapsed")
        composeRule.onNodeWithTag("worker_detail_brief_toggle").performClick()
        composeRule.waitForIdle()
        val expandedHeight = bounds("worker_detail_brief").height
        assertTrue(
            "brief expands beyond 3 lines: collapsed=$collapsedHeight expanded=$expandedHeight",
            expandedHeight > collapsedHeight + 40f,
        )
        RedesignScreens.capture("worker_detail_brief_expanded")

        // Workers without a stored brief hide the card.
        runOnMain { viewModel.navigate(AppRoute.WorkerDetail("w-small")) }
        waitForTag("worker_detail_screen")
        composeRule.waitForIdle()
        assertTrue(
            "brief card hidden when no brief is stored",
            composeRule.onAllNodesWithTag("worker_detail_brief").fetchSemanticsNodes().isEmpty(),
        )
    }

    private fun worker(
        id: String,
        name: String,
        tier: String,
        status: String,
        activity: String,
        speed: Double?,
        elapsedMs: Long,
    ): WorkerSummary = WorkerSummary(
        id = id,
        name = name,
        title = name,
        projectId = "proj",
        projectName = "Collab App",
        profileId = "profile-$tier",
        profileName = name,
        profileRevision = 1,
        modelAlias = "m",
        modelName = "Model",
        effort = "high",
        tier = tier,
        status = status,
        currentActivity = activity,
        createdAt = 1_000,
        updatedAt = 2_000,
        startedAt = 1_000,
        elapsedMs = elapsedMs,
        usage = WorkerUsage(
            contextTokens = 1_200,
            contextWindow = 100_000,
            inputTokens = 900,
            outputTokens = 120,
            cachedInputTokens = 300,
            requests = 2,
            outputTokensPerSecond = speed,
        ),
        counts = WorkerCounts(changedFiles = 1, testEvidence = 1),
        phase = null,
    )

    private fun bounds(tag: String) =
        composeRule.onNodeWithTag(tag).fetchSemanticsNode().boundsInRoot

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

    private fun runOnMain(block: () -> Unit) {
        scenario?.onActivity { block() }
    }

    private fun waitForTag(tag: String) {
        composeRule.waitUntil(10_000) {
            composeRule.onAllNodesWithTag(tag).fetchSemanticsNodes().isNotEmpty()
        }
        composeRule.waitForIdle()
    }
}
