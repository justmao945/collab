package app.collab

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.unit.dp
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import app.collab.director.DirectorActivityInfo
import app.collab.director.DirectorPhase
import app.collab.model.WorkerSummary
import app.collab.model.WorkerUsage
import app.collab.ui.DirectorActivityIndicator
import app.collab.ui.TimelineRow
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/** Renders the real chat composables to verify card layout/translucency and status metrics. */
@RunWith(AndroidJUnit4::class)
class ChatCardAndStatusUiTest {
    @get:Rule
    val composeRule = createComposeRule()

    @Test
    fun taskCardSummaryUsesFullWidthAndMetricsAlignRight() {
        val item = TimelineItem(
            id = "worker:w-card",
            role = "task",
            kind = "task",
            content = "",
            createdAt = 100L,
            status = "running",
            refId = "w-card",
            title = "Rebrand to 小萌 Sprout",
        )
        val worker = WorkerSummary(
            id = "w-card",
            name = "Good Worker",
            title = "Rebrand to 小萌 Sprout",
            projectId = "proj",
            projectName = "Craft",
            profileId = "good",
            profileName = "Good Worker",
            tier = "good",
            status = "running",
            phase = "working",
            currentActivity = "正在整理品牌方案与图标细节，同时检查桌面与手机端预览效果",
            startedAt = System.currentTimeMillis() - 65_000L,
            usage = WorkerUsage(outputTokensPerSecond = 217.0),
        )
        composeRule.setContent {
            MaterialTheme {
                Box(
                    modifier = Modifier
                        .background(
                            Brush.linearGradient(listOf(Color(0xFF7B2CBF), Color(0xFF3A0CA3))),
                        )
                        .padding(horizontal = 18.dp, vertical = 24.dp),
                ) {
                    TimelineRow(
                        item = item,
                        worker = worker,
                        onOpenWorker = { _, _ -> Unit },
                    )
                }
            }
        }
        composeRule.onNodeWithTag("timeline_task").assertIsDisplayed()
        composeRule.waitForIdle()
        val card = composeRule.onNodeWithTag("timeline_task", useUnmergedTree = true)
            .fetchSemanticsNode().boundsInRoot
        val title = composeRule.onNodeWithText("Rebrand to 小萌 Sprout", useUnmergedTree = true)
            .fetchSemanticsNode().boundsInRoot
        val summary = composeRule.onNodeWithText(
            "正在整理品牌方案与图标细节，同时检查桌面与手机端预览效果",
            useUnmergedTree = true,
        ).fetchSemanticsNode().boundsInRoot
        val metrics = composeRule.onNodeWithTag("worker_card_metrics", useUnmergedTree = true)
            .fetchSemanticsNode().boundsInRoot
        val density = composeRule.density.density

        assertTrue(
            "summary starts at card content edge instead of indenting next to icon: summaryLeft=${summary.left} titleLeft=${title.left}",
            title.left - summary.left >= 30f * density,
        )
        assertTrue(
            "summary spans the card's inner width: summaryWidth=${summary.width} cardWidth=${card.width}",
            summary.width >= card.width - 32f * density,
        )
        assertTrue(
            "metrics sit on the right side of the card: cardRight=${card.right} metricsRight=${metrics.right}",
            card.right - metrics.right < 22f * density,
        )
        saveScreenshot("chat_translucent_card.png")
    }

    @Test
    fun statusIndicatorTicksOncePerSecondAndShowsToolAndSpeed() {
        val fakeNow = mutableLongStateOf(10_000L)
        val phase = mutableStateOf(DirectorPhase.THINKING)
        val info = mutableStateOf(
            DirectorActivityInfo(phaseStartedAt = 10_000L, tokensPerSecond = 42),
        )
        composeRule.setContent {
            MaterialTheme {
                Column(Modifier.padding(16.dp)) {
                    DirectorActivityIndicator(
                        phase = phase.value,
                        activityInfo = info.value,
                        clock = { fakeNow.longValue },
                    )
                }
            }
        }
        composeRule.onNodeWithTag("assistant_activity").assertIsDisplayed()
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        composeRule.waitUntil(3_000) {
            statusText().contains(context.getString(R.string.status_elapsed_seconds, 0)) &&
                statusText().contains("42 tok/s")
        }
        saveScreenshot("chat_status_thinking_metrics.png")

        fakeNow.longValue = 10_000L
        phase.value = DirectorPhase.TOOL_CALLING
        info.value = DirectorActivityInfo(
            phaseStartedAt = 10_000L,
            toolName = "task",
            toolStartedAt = 10_000L,
            toolIndex = 1,
            toolCount = 3,
        )
        fakeNow.longValue = 13_100L // picked up by the running 1-second ticker coroutine
        val expectedThreeSec = context.getString(R.string.status_elapsed_seconds, 3)
        composeRule.waitUntil(3_000) { statusText().contains(expectedThreeSec) }
        assertTrue(statusText().contains("task (1/3)"))
        saveScreenshot("chat_status_tool_metrics.png")
    }

    private fun statusText(): String = composeRule
        .onNodeWithTag("assistant_activity_status")
        .fetchSemanticsNode()
        .config[SemanticsProperties.Text]
        .joinToString("") { it.text }

    private fun saveScreenshot(name: String) {
        RedesignScreens.capture(name.removeSuffix(".png"))
    }
}
