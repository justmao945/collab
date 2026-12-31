package app.collab

import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.text.style.TextOverflow
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import app.collab.model.ChildAgentTier
import app.collab.model.ProjectInfo
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith

/**
 * Verifies tier summary chips at the phone's large font scale: role and thinking chips keep their
 * intrinsic width and never ellipsize; only the model chip may shrink with an ellipsis.
 */
@RunWith(AndroidJUnit4::class)
class ChildAgentChipsTest : ChildAgentScreenshotTestBase() {
    @Test
    fun fixtureAndLongModelChipsNeverEllipsizeRoleOrThinking() {
        val bounds = launchOmpTiers(
            models = listOf(
                "DeepSeek V4.1 Flash 1214",
                "DeepSeek V4.1 Flash 1214",
                "Kimi K3.2 Flash Preview 2026-01-15",
            ),
            efforts = listOf("low", "high", "max"),
        )
        recordChipBounds(bounds)
        for (tier in listOf("small", "good", "slow")) {
            assertNeverEllipsized(chipTag(tier, 0))
            assertNeverEllipsized(chipTag(tier, 2))
            assertChipKeepsIntrinsicWidth(tier, 0)
            assertChipKeepsIntrinsicWidth(tier, 2)
        }
        capture("zh-1.15-child-agent-chips.png")
    }

    @Test
    fun modelChipWiderThanRowEllipsizesInsideRow() {
        val bounds = launchOmpTiers(
            models = listOf(
                "Kimi K3.2 Flash Preview 2026-01-15 Ultra Extended Edition Model Name",
                "Kimi K3.2 Flash Preview 2026-01-15 Ultra Extended Edition Model Name",
                "Kimi K3.2 Flash Preview 2026-01-15 Ultra Extended Edition Model Name",
            ),
            efforts = listOf("low", "high", "max"),
        )
        recordChipBounds(bounds)
        for (tier in listOf("small", "good", "slow")) {
            val model = chipTag(tier, 1)
            val rowTag = "child_agent_group_tier_summary_$tier"
            val row = bounds(rowTag)
            val modelBounds = bounds(model)
            assertTrue("model chip must stay inside the row: $modelBounds vs $row", fits(modelBounds, row))
            val layout = layoutResult(model)
            assertTrue(
                "model chip must ellipsize when wider than row: " +
                    "ellipsis=${layout.isLineEllipsized(0)} lineEnd=${layout.getLineEnd(0)}/" +
                    "len=${layout.layoutInput.text.length} size=${layout.size} row=$row",
                layout.isLineEllipsized(0) || layout.getLineEnd(0) < layout.layoutInput.text.length,
            )
            assertEquals("model chip stays one line", 1, layout.lineCount)
            assertTrue(
                "model chip must use ellipsis",
                layout.layoutInput.overflow == TextOverflow.Ellipsis,
            )
            assertNeverEllipsized(chipTag(tier, 0))
            assertNeverEllipsized(chipTag(tier, 2))
        }
    }

    private fun launchOmpTiers(models: List<String>, efforts: List<String>): List<Triple<String, String, String>> {
        assumeTrue(
            "Per-app locale switching requires Android 13+",
            android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.TIRAMISU,
        )
        setLocale("zh-CN")
        CollabTestSupport.setNightMode("yes")
        val builtin = ChildAgentTier.ordered.map { fakeBuiltinAgent(it) }
        val omp = listOf(
            fakeOmpAgent(ChildAgentTier.SMALL).copy(modelName = models[0], effort = efforts[0]),
            fakeOmpAgent(ChildAgentTier.GOOD).copy(modelName = models[1], effort = efforts[1]),
            fakeOmpAgent(ChildAgentTier.SLOW).copy(modelName = models[2], effort = efforts[2]),
        )
        val allAgents = builtin + omp
        val gateway = FakeUiNodeGateway().apply {
            projects = listOf(ProjectInfo("p1", "App", "/work/p1", 0))
            agents = allAgents
            agentDetails = allAgents.associate { it.id to fakeAgentDetail(it) }
        }
        assertTrue(runBlocking { app.container.resetForTests(gateway, FakeUiKimiGateway()) })
        runBlocking { app.container.stores!!.cache.savePaired(CollabTestSupport.pairedNode()) }
        launchAndWait(expectAgents = 6)
        runOnMain { viewModel.navigate(AppRoute.Agents) }
        waitForTag("settings_agents_screen")
        waitForTag("agent_row_children")
        composeRule.onNodeWithTag("agent_row_children").performClick()
        waitForTag("settings_child_agents_screen")
        waitForTag("child_agent_group_omp")
        composeRule.onNodeWithTag("child_agent_group_omp").performClick()
        waitForTag("settings_child_agent_group_screen")
        waitForTag("child_agent_group_use")
        listOf("small", "good", "slow").forEach { waitForTag("child_agent_group_tier_$it") }
        composeRule.waitForIdle()
        return boundsByTier()
    }

    private fun boundsByTier(): List<Triple<String, String, String>> =
        listOf("small", "good", "slow").map { tier ->
            Triple(
                bounds(chipTag(tier, 0)).toText(),
                bounds(chipTag(tier, 1)).toText(),
                bounds(chipTag(tier, 2)).toText(),
            )
        }

    private fun recordChipBounds(lines: List<Triple<String, String, String>>) {
        val fontScale = InstrumentationRegistry.getInstrumentation()
            .targetContext.resources.configuration.fontScale
        val tiers = listOf("small", "good", "slow")
        val banner = buildString {
            append("fontScale=$fontScale")
            for ((index, tier) in tiers.withIndex()) {
                val row = bounds("child_agent_group_tier_summary_$tier")
                append(" $tier[role=${lines[index].first} model=${lines[index].second} " +
                    "thinking=${lines[index].third} row=$row]")
            }
        }
        recordBanner(banner)
    }

    private fun assertChipKeepsIntrinsicWidth(tier: String, index: Int) {
        val tag = chipTag(tier, index)
        val layout = layoutResult(tag)
        val chip = bounds(tag)
        assertTrue(
            "chip must keep intrinsic text width plus padding: chip=$chip layout=${layout.size}",
            chip.width >= layout.size.width + dp(10f),
        )
    }

    private fun assertNeverEllipsized(tag: String) {
        val layout = layoutResult(tag)
        val info = "$tag ellipsis=${layout.isLineEllipsized(0)} lineEnd=${layout.getLineEnd(0)}/" +
            "len=${layout.layoutInput.text.length} lines=${layout.lineCount} size=${layout.size} " +
            "constraints=${layout.layoutInput.constraints} text=${layout.layoutInput.text}"
        assertFalse("$info must not ellipsize", layout.isLineEllipsized(0))
        assertEquals("$info must not clip text", layout.layoutInput.text.length, layout.getLineEnd(0))
        assertEquals("$info stays one line", 1, layout.lineCount)
    }

    private fun layoutResult(tag: String): TextLayoutResult {
        val node = composeRule.onNodeWithTag(tag, useUnmergedTree = true).fetchSemanticsNode()
        val action = node.config[SemanticsActions.GetTextLayoutResult].action
        assertNotNull("no text layout action for $tag", action)
        val results = mutableListOf<TextLayoutResult>()
        check(action!!.invoke(results)) { "text layout action failed for $tag" }
        return results.single()
    }

    private fun chipTag(tier: String, index: Int) = "child_agent_group_tier_chip_${tier}_$index"

    private fun Rect.toText(): String =
        "(${left.toInt()},${top.toInt()},${right.toInt()},${bottom.toInt()} w=${width.toInt()} h=${height.toInt()})"
}
