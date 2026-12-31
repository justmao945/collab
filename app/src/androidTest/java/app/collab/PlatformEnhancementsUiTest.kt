package app.collab

import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertTextContains
import androidx.compose.ui.test.junit4.createEmptyComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.performTextReplacement
import androidx.lifecycle.ViewModelProvider
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import app.collab.model.NodeInfo
import app.collab.model.ProjectInfo
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class PlatformEnhancementsUiTest {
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
        closeScenario()
        runCatching {
            runBlocking {
                app.container.stores?.settings?.setAppLockEnabled(false)
                app.container.appLockController.setEnabled(false)
                app.container.closeForTests()
            }
        }
    }

    @Test
    fun pastePairingRejectsInvalidPayloadInlineAndPairsValidPayload() {
        val gateway = FakeUiNodeGateway().apply {
            projects = listOf(ProjectInfo("fixture", "Fixture", "/work", 0))
        }
        assertTrue(runBlocking { app.container.resetForTests(gateway, FakeUiKimiGateway()) })
        launchAndWait { true }
        runOnMain { viewModel.navigate(AppRoute.PairScanner) }
        waitForTag("pair_scanner_screen")
        composeRule.onNodeWithTag("pair_paste_open").performClick()
        waitForTag("pair_paste_input")
        composeRule.onNodeWithTag("pair_paste_input").performTextInput("not-a-pairing-code")
        composeRule.onNodeWithTag("pair_paste_submit").performClick()
        waitForTag("pair_paste_error")
        composeRule.onNodeWithTag("pair_paste_error").assertIsDisplayed()
        composeRule.onNodeWithText("This is not a valid pairing code.", substring = true)
            .assertIsDisplayed()
        assertTrue(
            "invalid payload must not reach the node",
            gateway.calls.none { it.startsWith("pair:") },
        )

        composeRule.onNodeWithTag("pair_paste_input")
            .performTextReplacement(CollabTestSupport.qrPayload())
        composeRule.onNodeWithTag("pair_paste_submit").performClick()
        CollabTestSupport.waitFor("node paired through paste fallback") {
            viewModel.uiState.value.pairedNodes.any { it.nodeId == CollabTestSupport.TEST_NODE_ID }
        }
        assertTrue(
            "valid payload uses the sealed pairing path",
            gateway.calls.any { it.startsWith("pair:${CollabTestSupport.TEST_NODE_ID}:") },
        )
        waitForTag("settings_node_screen")
    }

    @Test
    fun aboutRowShowsVersionNodeVersionAndRedactedDiagnostics() {
        val gateway = FakeUiNodeGateway().apply {
            nodeInfo = NodeInfo(
                nodeId = CollabTestSupport.TEST_NODE_ID,
                nodeName = "Test Node",
                version = "0.2.0",
                startedAt = "2026-01-01T00:00:00Z",
            )
            projects = listOf(ProjectInfo("fixture", "Fixture", "/work", 0))
        }
        assertTrue(runBlocking { app.container.resetForTests(gateway, FakeUiKimiGateway()) })
        runBlocking { app.container.stores!!.cache.savePaired(CollabTestSupport.pairedNode()) }
        launchAndWait { it.nodeInfoByNode[CollabTestSupport.TEST_NODE_ID] != null }

        runOnMain { viewModel.navigate(AppRoute.Node) }
        waitForTag("settings_node_screen")
        waitForTag("node_version_${CollabTestSupport.TEST_NODE_ID}")
        composeRule.onNodeWithTag("node_version_${CollabTestSupport.TEST_NODE_ID}")
            .assertTextContains("Version 0.2.0")

        runOnMain { viewModel.navigate(AppRoute.Settings) }
        waitForTag("settings_screen")
        composeRule.onNodeWithTag("settings_about").performScrollTo().performClick()
        waitForTag("about_screen")
        composeRule.onNodeWithTag("about_version").assertTextContains("1.0")
        composeRule.onNodeWithTag("about_build").assertIsDisplayed()
        waitForTag("about_node_version_${CollabTestSupport.TEST_NODE_ID}")
        composeRule.onNodeWithTag("about_node_version_${CollabTestSupport.TEST_NODE_ID}")
            .assertTextContains("Version 0.2.0")

        composeRule.onNodeWithTag("about_diagnostics_button").performScrollTo().performClick()
        waitForTag("diag_report")
        composeRule.waitUntil(10_000) {
            composeRule.onAllNodesWithText("db_keystore: ok", substring = true)
                .fetchSemanticsNodes().isNotEmpty()
        }
        assertTrue(
            "diagnostics report must never contain secrets",
            composeRule.onAllNodesWithText(CollabTestSupport.TEST_TOKEN, substring = true)
                .fetchSemanticsNodes().isEmpty() &&
                composeRule.onAllNodesWithText(CollabTestSupport.TEST_KEY, substring = true)
                    .fetchSemanticsNodes().isEmpty(),
        )
        composeRule.onNodeWithTag("diag_close_button").performClick()
        composeRule.waitForIdle()
        assertTrue(
            composeRule.onAllNodesWithTag("diag_dialog").fetchSemanticsNodes().isEmpty(),
        )
    }

    @Test
    fun appLockSettingPersistsAndLockScreenRendersWithUnlockButton() {
        assertTrue(runBlocking { app.container.resetForTests(FakeUiNodeGateway(), FakeUiKimiGateway()) })
        launchAndWait { true }
        runOnMain { viewModel.navigate(AppRoute.Settings) }
        waitForTag("settings_screen")
        composeRule.onNodeWithTag("applock_switch").performScrollTo().performClick()
        CollabTestSupport.waitFor("app lock preference persisted") {
            runBlocking { app.container.stores?.settings?.getAppLockEnabled() == true }
        }
        CollabTestSupport.waitFor("app lock state reflected") {
            viewModel.uiState.value.appLockEnabled
        }
        closeScenario()

        val relaunched = ActivityScenario.launch(MainActivity::class.java)
        scenario = relaunched
        relaunched.onActivity { activity ->
            viewModel = ViewModelProvider(activity)[CollabViewModel::class.java]
        }
        waitForTag("applock_screen")
        waitForTag("applock_unlock_button")
        composeRule.onNodeWithTag("applock_unlock_button").assertIsDisplayed()
        composeRule.onNodeWithText("Unlock").assertIsDisplayed()
        assertFalse(
            "locked app must not reveal chat content",
            composeRule.onAllNodesWithTag("empty_state").fetchSemanticsNodes().isNotEmpty(),
        )
    }

    @Test
    fun systemBackFromAboutReturnsToSettings() {
        assertTrue(runBlocking { app.container.resetForTests(FakeUiNodeGateway(), FakeUiKimiGateway()) })
        launchAndWait { true }
        runOnMain { viewModel.navigate(AppRoute.Settings) }
        waitForTag("settings_screen")
        composeRule.onNodeWithTag("settings_about").performScrollTo().performClick()
        waitForTag("about_screen")
        runOnMain {
            scenario?.onActivity { activity ->
                activity.onBackPressedDispatcher.onBackPressed()
            }
        }
        waitForTag("settings_screen")
        assertTrue(
            composeRule.onAllNodesWithTag("about_screen").fetchSemanticsNodes().isEmpty(),
        )
    }

    private fun launchAndWait(ready: (CollabUiState) -> Boolean) {
        val launched = ActivityScenario.launch(MainActivity::class.java)
        scenario = launched
        launched.onActivity { activity ->
            activity.window.clearFlags(android.view.WindowManager.LayoutParams.FLAG_SECURE)
            viewModel = ViewModelProvider(activity)[CollabViewModel::class.java]
        }
        CollabTestSupport.waitFor("ui loaded") {
            !viewModel.uiState.value.loading && ready(viewModel.uiState.value)
        }
        composeRule.waitForIdle()
    }

    private fun closeScenario() {
        runCatching { scenario?.close() }
        scenario = null
    }

    private fun runOnMain(block: () -> Unit) {
        scenario?.onActivity { block() } ?: block()
    }

    private fun waitForTag(tag: String) {
        composeRule.waitUntil(10_000) {
            composeRule.onAllNodesWithTag(tag).fetchSemanticsNodes().isNotEmpty()
        }
        composeRule.waitForIdle()
    }
}
