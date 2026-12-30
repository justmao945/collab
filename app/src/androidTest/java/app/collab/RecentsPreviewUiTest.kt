package app.collab

import android.view.WindowManager
import androidx.compose.ui.test.junit4.createEmptyComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.lifecycle.ViewModelProvider
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import app.collab.provider.ProviderCatalog
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class RecentsPreviewUiTest {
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

    private fun hasTag(tag: String): Boolean =
        composeRule.onAllNodesWithTag(tag).fetchSemanticsNodes().isNotEmpty()

    private fun waitForTag(tag: String) {
        composeRule.waitUntil(10_000) { hasTag(tag) }
        composeRule.waitForIdle()
    }

    private fun isSecure(activity: MainActivity): Boolean =
        activity.window.attributes.flags and WindowManager.LayoutParams.FLAG_SECURE != 0

    @Test
    fun mainWindowAllowsRecentsPreviewAndOnlySecuresRevealedProviderKey() {
        assertTrue(runBlocking { app.container.resetForTests(FakeUiNodeGateway(), FakeUiKimiGateway()) })
        runBlocking { app.container.stores!!.settings.saveApiKey("test-provider-key") }
        val launched = ActivityScenario.launch(MainActivity::class.java)
        scenario = launched
        val ref = AtomicReference<CollabViewModel>()
        launched.onActivity { activity ->
            ref.set(ViewModelProvider(activity)[CollabViewModel::class.java])
            assertEquals(
                "main window must not blank Recents/screenshots",
                0,
                activity.window.attributes.flags and WindowManager.LayoutParams.FLAG_SECURE,
            )
        }
        val viewModel = requireNotNull(ref.get())
        CollabTestSupport.waitFor("loaded") { !viewModel.uiState.value.loading }
        composeRule.waitForIdle()

        CollabTestSupport.onMain {
            viewModel.navigate(AppRoute.ProviderDetail(ProviderCatalog.KIMI_CODE))
        }
        waitForTag("kimi_toggle_reveal")
        CollabTestSupport.waitFor("provider keys loaded") {
            viewModel.uiState.value.providerKeysLoadedReady
        }
        composeRule.waitForIdle()
        assertEquals("masked key keeps normal previews", false, secureFlag(launched))

        composeRule.onNodeWithTag("kimi_toggle_reveal").performClick()
        composeRule.waitForIdle()
        CollabTestSupport.waitFor("revealed key secures window") { secureFlag(launched) }
        composeRule.onNodeWithTag("kimi_toggle_reveal").performClick()
        composeRule.waitForIdle()
        CollabTestSupport.waitFor("hidden key restores previews") { !secureFlag(launched) }
    }

    private fun secureFlag(scenario: ActivityScenario<MainActivity>): Boolean {
        val secure = AtomicBoolean(false)
        scenario.onActivity { activity -> secure.set(isSecure(activity)) }
        return secure.get()
    }
}
