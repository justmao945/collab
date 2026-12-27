package app.collab

import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.junit4.createEmptyComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.performTextReplacement
import androidx.lifecycle.ViewModelProvider
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import app.collab.provider.ProviderCatalog
import app.collab.provider.ProviderUsage
import app.collab.provider.ProviderUsageLimit
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class ProviderUsageUiTest {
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
        runCatching { runBlocking { app.container.closeForTests() } }
    }

    private fun waitForTag(tag: String) {
        composeRule.waitUntil(10_000) {
            composeRule.onAllNodesWithTag(tag).fetchSemanticsNodes().isNotEmpty()
        }
        composeRule.waitForIdle()
    }

    private fun waitForText(text: String) {
        composeRule.waitUntil(10_000) {
            composeRule.onAllNodesWithText(text, substring = true, useUnmergedTree = true)
                .fetchSemanticsNodes().isNotEmpty()
        }
        composeRule.waitForIdle()
    }

    private fun usagePercent(): Double? {
        val state = viewModel.uiState.value.providerUsage[ProviderCatalog.KIMI_CODE]
        return (state as? ProviderUsageState.Ready)?.usage?.limits?.firstOrNull()?.percent
    }

    @Test
    fun savedKeyChangesRefreshUsageThroughInjectedFakeGateway() {
        val gateway = FakeUiKimiGateway().apply {
            providerUsageResponder = { _, key ->
                when (key) {
                    "sk-first" -> ProviderUsage(
                        listOf(ProviderUsageLimit("rolling", "ok", 25.0, "2026-12-27T10:00:00Z")),
                    )
                    "sk-second" -> ProviderUsage(
                        listOf(ProviderUsageLimit("rolling", "ok", 64.0, "2026-12-27T10:00:00Z")),
                    )
                    else -> ProviderUsage(emptyList())
                }
            }
        }
        assertTrue(runBlocking { app.container.resetForTests(FakeUiNodeGateway(), gateway) })
        val launched = ActivityScenario.launch(MainActivity::class.java)
        scenario = launched
        launched.onActivity { activity ->
            activity.window.clearFlags(android.view.WindowManager.LayoutParams.FLAG_SECURE)
            viewModel = ViewModelProvider(activity)[CollabViewModel::class.java]
        }
        CollabTestSupport.waitFor("ui loaded") { !viewModel.uiState.value.loading }
        composeRule.waitForIdle()

        CollabTestSupport.onMain {
            viewModel.navigate(AppRoute.ProviderDetail(ProviderCatalog.KIMI_CODE))
        }
        waitForTag("provider_detail_screen")
        waitForTag("kimi_key_input")
        CollabTestSupport.waitFor("provider keys loaded") {
            viewModel.uiState.value.providerKeysLoadedReady &&
                viewModel.uiState.value.providerUsage[ProviderCatalog.KIMI_CODE] ==
                ProviderUsageState.NotConfigured
        }
        waitForText("Save a plan API key to see it")
        assertTrue("missing key must not call the gateway", gateway.providerUsageCalls.isEmpty())

        composeRule.onNodeWithTag("kimi_key_input").performTextInput("sk-first")
        composeRule.waitForIdle()
        composeRule.onNodeWithTag("kimi_save_button").assertIsEnabled().performClick()
        CollabTestSupport.waitFor("first usage loaded") {
            gateway.providerUsageCalls.size == 1 && usagePercent() == 25.0
        }
        assertEquals(ProviderCatalog.KIMI_CODE to "sk-first", gateway.providerUsageCalls[0])
        waitForText("25%")
        waitForTag("provider_usage_header")
        waitForText("Resets")
        val minTouchPx = 48f *
            InstrumentationRegistry.getInstrumentation().targetContext.resources.displayMetrics.density
        val refreshBounds = composeRule.onNodeWithTag("provider_usage_refresh")
            .fetchSemanticsNode().boundsInRoot
        assertEquals("refresh action width stays a compact 48dp target", minTouchPx, refreshBounds.width, 1.5f)
        assertEquals("refresh action height stays a 48dp target", minTouchPx, refreshBounds.height, 1.5f)

        composeRule.onNodeWithTag("kimi_key_input").performTextReplacement("sk-second")
        composeRule.waitForIdle()
        composeRule.onNodeWithTag("kimi_save_button").assertIsEnabled().performClick()
        CollabTestSupport.waitFor("saved-key change refreshes usage") {
            gateway.providerUsageCalls.size == 2 && usagePercent() == 64.0
        }
        assertEquals(ProviderCatalog.KIMI_CODE to "sk-second", gateway.providerUsageCalls[1])
        waitForText("64%")

        gateway.providerUsageResponder = { _, _ -> throw IllegalStateException("fake usage failure") }
        composeRule.onNodeWithTag("provider_usage_refresh").performScrollTo().performClick()
        CollabTestSupport.waitFor("usage error surfaced") {
            gateway.providerUsageCalls.size == 3 &&
                viewModel.uiState.value.providerUsage[ProviderCatalog.KIMI_CODE] ==
                ProviderUsageState.Error
        }
        waitForText("Usage unavailable")
        waitForText("Could not load. Tap to retry")

        gateway.providerUsageResponder = { _, key ->
            ProviderUsage(
                listOf(
                    ProviderUsageLimit(
                        "rolling",
                        "ok",
                        if (key == "sk-second") 64.0 else 0.0,
                        "2026-12-27T10:00:00Z",
                    ),
                ),
            )
        }
        composeRule.onNodeWithTag("provider_usage_retry").performScrollTo().performClick()
        CollabTestSupport.waitFor("retry reloads usage") {
            gateway.providerUsageCalls.size == 4 && usagePercent() == 64.0
        }
        assertEquals("sk-second", gateway.providerUsageCalls[3].second)

        composeRule.onNodeWithTag("kimi_key_input").performTextReplacement("")
        composeRule.waitForIdle()
        composeRule.onNodeWithTag("kimi_save_button").performScrollTo().assertIsEnabled().performClick()
        CollabTestSupport.waitFor("cleared key removes usage without fetching") {
            viewModel.uiState.value.providerKeyPresent[ProviderCatalog.KIMI_CODE] != true &&
                viewModel.uiState.value.providerUsage[ProviderCatalog.KIMI_CODE] ==
                ProviderUsageState.NotConfigured
        }
        assertEquals(4, gateway.providerUsageCalls.size)
        waitForText("Save a plan API key to see it")
    }
}
