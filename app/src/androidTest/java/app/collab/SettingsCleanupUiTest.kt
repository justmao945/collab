package app.collab

import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.junit4.createEmptyComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.lifecycle.ViewModelProvider
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import app.collab.model.NodeInfo
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/** Verifies the cleaned Settings root (no About, no App lock) and Agent settings (no approval/budget). */
@RunWith(AndroidJUnit4::class)
class SettingsCleanupUiTest {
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
        runCatching { CollabTestSupport.setNightMode("no") }
        runCatching { runBlocking { app.container.closeForTests() } }
    }

    @Test
    fun settingsRootAndAgentSettingsAreCleanWithoutAboutOrAppLock() {
        seed()
        launch()
        runOnMain { viewModel.navigate(AppRoute.Settings) }
        waitForTag("settings_screen")
        composeRule.onNodeWithTag("settings_agent").assertExists()
        composeRule.onNodeWithTag("settings_memory").assertExists()
        composeRule.onNodeWithTag("settings_large_models").assertExists()
        composeRule.onNodeWithTag("settings_wallpaper").assertExists()
        composeRule.onNodeWithTag("settings_node").assertExists()
        assertTrue(
            "About row removed",
            composeRule.onAllNodesWithTag("settings_about").fetchSemanticsNodes().isEmpty() &&
                composeRule.onAllNodesWithText("About").fetchSemanticsNodes().isEmpty(),
        )
        assertTrue(
            "App lock row removed",
            composeRule.onAllNodesWithTag("applock_row").fetchSemanticsNodes().isEmpty() &&
                composeRule.onAllNodesWithTag("applock_switch").fetchSemanticsNodes().isEmpty() &&
                composeRule.onAllNodesWithText("App lock").fetchSemanticsNodes().isEmpty(),
        )
        RedesignScreens.capture("settings_clean_light")

        composeRule.onNodeWithTag("settings_agent").performClick()
        waitForTag("settings_agents_screen")
        composeRule.onNodeWithTag("agent_row_director").performClick()
        waitForTag("settings_agent_screen")
        composeRule.waitForIdle()
        assertTrue(
            "agent settings removes memory and approval/budget controls",
            composeRule.onAllNodesWithTag("director_memory_section").fetchSemanticsNodes().isEmpty() &&
                listOf(
                    "agent_auto_approve_switch",
                    "agent_token_budget_field",
                    "agent_token_budget_text",
                ).all { tag -> composeRule.onAllNodesWithTag(tag).fetchSemanticsNodes().isEmpty() } &&
                composeRule.onAllNodesWithText("Token budget per turn").fetchSemanticsNodes().isEmpty() &&
                composeRule.onAllNodesWithText("Auto-approve actions").fetchSemanticsNodes().isEmpty(),
        )
        composeRule.onNodeWithTag("agent_prompt_toggle").assertExists()
        RedesignScreens.capture("agent_settings_clean")

        // Node version still shows on the Node page (moved from the removed About screen).
        runOnMain { viewModel.navigate(AppRoute.Node) }
        waitForTag("settings_node_screen")
        waitForTag("node_version_${CollabTestSupport.TEST_NODE_ID}")
        val version = composeRule.onNodeWithTag("node_version_${CollabTestSupport.TEST_NODE_ID}")
            .fetchSemanticsNode().config[SemanticsProperties.Text].joinToString("") { it.text }
        assertTrue("node version visible: $version", version.contains("Version 0.2.0"))
    }

    @Test
    fun settingsRootLooksCleanInDarkTheme() {
        CollabTestSupport.setNightMode("yes")
        seed()
        launch()
        runOnMain { viewModel.navigate(AppRoute.Settings) }
        waitForTag("settings_screen")
        composeRule.waitForIdle()
        RedesignScreens.capture("settings_clean_dark")
    }

    private fun seed() {
        val gateway = FakeUiNodeGateway().apply {
            nodeInfo = NodeInfo(
                nodeId = CollabTestSupport.TEST_NODE_ID,
                nodeName = "Test Node",
                version = "0.2.0",
                startedAt = "2026-01-01T00:00:00Z",
            )
        }
        assertTrue(runBlocking { app.container.resetForTests(gateway, FakeUiKimiGateway()) })
        runBlocking { app.container.stores!!.cache.savePaired(CollabTestSupport.pairedNode()) }
    }

    private fun launch() {
        val launched = ActivityScenario.launch(MainActivity::class.java)
        scenario = launched
        launched.onActivity { activity ->
            activity.window.clearFlags(android.view.WindowManager.LayoutParams.FLAG_SECURE)
            viewModel = ViewModelProvider(activity)[CollabViewModel::class.java]
        }
        CollabTestSupport.waitFor("ui loaded") {
            !viewModel.uiState.value.loading && viewModel.uiState.value.nodeInfoByNode.isNotEmpty()
        }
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
