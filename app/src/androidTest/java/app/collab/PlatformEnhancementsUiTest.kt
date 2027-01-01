package app.collab

import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createEmptyComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.performTextReplacement
import androidx.lifecycle.ViewModelProvider
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import app.collab.model.ProjectInfo
import kotlinx.coroutines.runBlocking
import org.junit.After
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
