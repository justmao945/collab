package app.collab

import androidx.compose.ui.test.assertContentDescriptionEquals
import androidx.compose.ui.test.junit4.createEmptyComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTextInput
import androidx.lifecycle.ViewModelProvider
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import app.collab.model.AgentSettings
import app.collab.model.ModelCompletion
import app.collab.model.TokenUsage
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class ContextRingUiTest {
    @get:Rule
    val composeRule = createEmptyComposeRule()

    private lateinit var app: CollabApplication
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
        runBlocking { app.container.closeForTests() }
    }

    @Test
    fun sendRingUsesRealPromptTokensAndAppearsOnlyAfterUsage() {
        val kimi = FakeUiKimiGateway().apply {
            enqueue(
                ModelCompletion(
                    content = "Measured answer",
                    reasoning = null,
                    toolCalls = emptyList(),
                    usage = TokenUsage(promptTokens = 262_144, completionTokens = 8, totalTokens = 262_152),
                    finishReason = "stop",
                ),
            )
        }
        val gateway = FakeUiNodeGateway()
        assertTrue(runBlocking { app.container.resetForTests(gateway, kimi) })
        runBlocking {
            app.container.stores!!.settings.saveApiKey("test-director-key")
            app.container.stores!!.settings.saveAgentSettings(AgentSettings())
        }
        val launched = ActivityScenario.launch(MainActivity::class.java)
        scenario = launched
        val ref = AtomicReference<CollabViewModel>()
        launched.onActivity { activity ->
            ref.set(ViewModelProvider(activity)[CollabViewModel::class.java])
        }
        val viewModel = requireNotNull(ref.get())
        CollabTestSupport.waitFor("chat loaded") { !viewModel.uiState.value.loading }
        composeRule.waitForIdle()

        assertTrue(
            "no usage yet must not show a fake ring",
            composeRule.onAllNodesWithTag("composer_context_ring").fetchSemanticsNodes().isEmpty(),
        )
        composeRule.onNodeWithTag("composer_action_button").assertContentDescriptionEquals("Send message")

        composeRule.onNodeWithTag("composer_input").performTextInput("Measure context usage")
        composeRule.onNodeWithTag("composer_action_button").performClick()
        CollabTestSupport.waitFor("usage recorded") { viewModel.uiState.value.lastPromptTokens == 262_144L }
        composeRule.waitForIdle()
        assertTrue(
            "context ring must appear with real usage",
            composeRule.onAllNodesWithTag("composer_context_ring").fetchSemanticsNodes().isNotEmpty(),
        )
        composeRule.onNodeWithTag("composer_action_button").assertContentDescriptionEquals(
            "Send message, Context usage: 50% (262144 / 524288 tokens)",
        )
    }
}
