package app.collab

import android.os.SystemClock
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import app.collab.model.ChildTierModelOverride
import app.collab.model.NodeProvider
import app.collab.model.ProjectInfo
import app.collab.provider.ModelCatalog
import app.collab.provider.ProviderCatalog
import java.io.File
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

/**
 * Phone-local built-in tier model/effort overrides: detail -> model picker -> detail -> group chips
 * -> restore defaults, including Node-side provider badges instead of local sign-in state.
 */
@RunWith(AndroidJUnit4::class)
class ChildTierModelUiTest : ChildAgentScreenshotTestBase() {
    private val context get() = InstrumentationRegistry.getInstrumentation().targetContext

    private fun captureShared(name: String) {
        composeRule.waitForIdle()
        SystemClock.sleep(350)
        InstrumentationRegistry.getInstrumentation().waitForIdleSync()
        val picturesDir = "/sdcard/Pictures/collab-tier-model"
        shell("mkdir -p $picturesDir")
        shell("screencap -p $picturesDir/${prefix}_$name")
        capture(name)
    }

    @Test
    fun builtinTierModelOverrideFlowPersistsAndResets() {
        CollabTestSupport.setNightMode("no")
        val gateway = FakeUiNodeGateway().apply {
            projects = listOf(ProjectInfo("p1", "App", "/work/p1", 0))
            agents = fakeNodeAgents(ompConfigured = true)
            agentDetails = fakeAgentDetails(ompConfigured = true)
            providers = listOf(
                NodeProvider(ProviderCatalog.KIMI_CODE, "Kimi Code", configured = true),
                NodeProvider(ProviderCatalog.OPENCODE_GO, "OpenCode Go", configured = false),
            )
        }
        assertTrue(runBlocking { app.container.resetForTests(gateway, FakeUiKimiGateway()) })
        runBlocking { app.container.stores!!.cache.savePaired(CollabTestSupport.pairedNode()) }
        launchAndWait(expectAgents = 6)

        val deepseekName = ModelCatalog.find(
            ProviderCatalog.OPENCODE_GO,
            ProviderCatalog.OPENCODE_GO_MODEL,
        )!!.name
        val kimiName = ModelCatalog.find(ProviderCatalog.KIMI_CODE, ProviderCatalog.KIMI_MODEL)!!.name
        val chooseText = context.getString(R.string.child_agent_model_choose)
        val customizedText = context.getString(R.string.child_agent_model_customized)
        val thinkingLow = context.getString(
            R.string.child_agent_summary_effort,
            context.getString(R.string.effort_low),
        )
        val thinkingMax = context.getString(
            R.string.child_agent_summary_effort,
            context.getString(R.string.effort_max),
        )
        val context1M = context.getString(R.string.child_agent_summary_context, "1M")

        runOnMain { viewModel.navigate(AppRoute.ChildAgents) }
        waitForTag("settings_child_agents_screen")
        waitForTag("child_agent_group_builtin")
        composeRule.onNodeWithTag("child_agent_group_builtin").performClick()
        waitForTag("settings_child_agent_group_screen")
        waitForTag("child_agent_group_tier_small")
        composeRule.onNodeWithTag("child_agent_group_tier_small").performClick()
        waitForTag("settings_child_agent_detail_screen")
        waitForTag("child_agent_detail_summary")
        waitForText(deepseekName)
        waitForText(chooseText)
        composeRule.onNodeWithTag("child_agent_effort_low").assertIsSelected()
        assertNoTag("child_agent_reset_model_override")
        captureShared("00-tier-detail-default.png")

        // Model picker: Node-side key badges only, never phone-local sign-in controls.
        composeRule.onNodeWithTag("child_agent_detail_summary").performClick()
        waitForTag("agent_model_picker_screen")
        assertEquals(
            AppRoute.ChildAgentTierModel("small", CollabTestSupport.TEST_NODE_ID),
            viewModel.uiState.value.route,
        )
        waitForText(context.getString(R.string.child_agent_provider_node_configured))
        waitForText(context.getString(R.string.child_agent_provider_node_missing))
        listOf(
            R.string.agent_sign_in,
            R.string.provider_api_key_saved_state,
            R.string.provider_api_key_missing_state,
        ).forEach { res ->
            assertTrue(
                "child tier picker hides local sign-in state",
                composeRule.onAllNodesWithText(context.getString(res), useUnmergedTree = true)
                    .fetchSemanticsNodes().isEmpty(),
            )
        }
        assertNoTag("picker_login_kimi-code")
        assertNoTag("picker_login_opencode-go")
        captureShared("01-tier-model-picker.png")

        composeRule.onNodeWithTag("agent_model_k3.1-pro").performScrollTo().performClick()
        CollabTestSupport.waitFor("small tier model override saved") {
            viewModel.uiState.value.builtinTierModelOverrides["small"] ==
                ChildTierModelOverride("k3.1-pro", "low")
        }
        CollabTestSupport.waitFor("small tier model override persisted") {
            runBlocking {
                app.container.stores!!.settings.getBuiltinTierModelOverride("small") ==
                    ChildTierModelOverride("k3.1-pro", "low")
            }
        }
        composeRule.waitForIdle()
        composeRule.onNodeWithTag("agent_model_k3.1-pro").assertIsSelected()
        captureShared("02-tier-model-picker-selected.png")

        // Back on detail the override shows as customized with the chosen model.
        composeRule.onNodeWithTag("top_bar_back").performClick()
        waitForTag("settings_child_agent_detail_screen")
        waitForTag("child_agent_detail_summary")
        waitForText(customizedText)
        waitForText(kimiName)
        composeRule.onNodeWithTag("child_agent_effort_low").assertIsSelected()
        captureShared("03-tier-detail-customized.png")

        // Effort change saves with the overridden model.
        composeRule.onNodeWithTag("child_agent_effort_max").performScrollTo().performClick()
        CollabTestSupport.waitFor("small tier effort updated") {
            viewModel.uiState.value.builtinTierModelOverrides["small"] ==
                ChildTierModelOverride("k3.1-pro", "max")
        }
        composeRule.waitForIdle()
        composeRule.onNodeWithTag("child_agent_effort_max").assertIsSelected()

        // Group tier card reflects the override chips.
        composeRule.onNodeWithTag("top_bar_back").performClick()
        waitForTag("settings_child_agent_group_screen")
        waitForTag("child_agent_group_tier_summary_small")
        assertSummaryChips("small", listOf(kimiName, thinkingMax, context1M))
        captureShared("04-tier-group-customized.png")

        // Restore defaults clears the override and all cards return to the Node config.
        composeRule.onNodeWithTag("child_agent_group_tier_small").performClick()
        waitForTag("settings_child_agent_detail_screen")
        waitForTag("child_agent_detail_summary")
        waitForText(customizedText)
        composeRule.onNodeWithTag("child_agent_reset_model_override")
            .performScrollTo()
            .performClick()
        CollabTestSupport.waitFor("small tier override cleared") {
            viewModel.uiState.value.builtinTierModelOverrides["small"] == null
        }
        CollabTestSupport.waitFor("cleared override persisted") {
            runBlocking { app.container.stores!!.settings.getBuiltinTierModelOverride("small") == null }
        }
        composeRule.waitForIdle()
        waitForText(deepseekName)
        waitForText(chooseText)
        assertNoTag("child_agent_reset_model_override")
        composeRule.onNodeWithTag("child_agent_effort_low").assertIsSelected()
        composeRule.onNodeWithTag("top_bar_back").performClick()
        waitForTag("settings_child_agent_group_screen")
        waitForTag("child_agent_group_tier_summary_small")
        assertSummaryChips("small", listOf(deepseekName, thinkingLow, context1M))
        captureShared("05-tier-group-default.png")

        // Effort-only change on the default detail keeps the effective Node model id.
        composeRule.onNodeWithTag("child_agent_group_tier_small").performClick()
        waitForTag("settings_child_agent_detail_screen")
        waitForTag("child_agent_detail_summary")
        composeRule.onNodeWithTag("child_agent_effort_high").performScrollTo().performClick()
        CollabTestSupport.waitFor("effort-only override keeps node model") {
            viewModel.uiState.value.builtinTierModelOverrides["small"] ==
                ChildTierModelOverride("deepseek-v4.1-flash", "high")
        }
        composeRule.waitForIdle()
        waitForText(customizedText)
        composeRule.onNodeWithTag("child_agent_reset_model_override")
            .performScrollTo()
            .performClick()
        CollabTestSupport.waitFor("effort-only override cleared") {
            viewModel.uiState.value.builtinTierModelOverrides["small"] == null
        }
    }
}
