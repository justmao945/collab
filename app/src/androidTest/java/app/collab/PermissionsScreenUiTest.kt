package app.collab

import android.os.PowerManager
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createEmptyComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.lifecycle.ViewModelProvider
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/** Covers the Craft-style permissions page: statuses, live refresh and system settings links. */
@RunWith(AndroidJUnit4::class)
class PermissionsScreenUiTest {
    @get:Rule
    val composeRule = createEmptyComposeRule()

    private lateinit var app: CollabApplication
    private var scenario: ActivityScenario<MainActivity>? = null

    @Before
    fun setUp() {
        app = CollabTestSupport.app()
        CollabTestSupport.grantPermissions()
        // Deterministic battery row baseline: ensure not whitelisted before page opens.
        CollabTestSupport.shell("dumpsys deviceidle whitelist -app.collab")
    }

    @After
    fun tearDown() {
        runCatching { CollabTestSupport.shell("dumpsys deviceidle whitelist -app.collab") }
        runCatching { scenario?.close() }
        scenario = null
        runCatching { runBlocking { app.container.closeForTests() } }
    }

    @Test
    fun permissionStatusesRefreshAutomaticallyAndRowsOpenSystemSettings() {
        assertTrue(runBlocking { app.container.resetForTests(FakeUiNodeGateway(), FakeUiKimiGateway()) })
        val launched = ActivityScenario.launch(MainActivity::class.java)
        scenario = launched
        lateinit var vm: CollabViewModel
        launched.onActivity { activity ->
            activity.window.clearFlags(android.view.WindowManager.LayoutParams.FLAG_SECURE)
            vm = ViewModelProvider(activity)[CollabViewModel::class.java]
        }
        CollabTestSupport.waitFor("ui loaded") { !vm.uiState.value.loading }
        composeRule.waitForIdle()
        launched.onActivity { vm.navigate(AppRoute.Settings) }
        waitForTag("settings_screen")
        composeRule.onNodeWithTag("settings_permissions").performScrollTo().performClick()
        waitForTag("settings_permissions_screen")

        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val onLabel = context.getString(R.string.permission_state_on)
        val offLabel = context.getString(R.string.permission_state_off)
        val systemLabel = context.getString(R.string.permission_state_settings)

        assertTrue(composeRule.onAllNodesWithTag("permission_battery").fetchSemanticsNodes().isNotEmpty())
        composeRule.onNodeWithTag("permission_background").assertIsDisplayed()
        composeRule.onNodeWithTag("permission_notifications").assertIsDisplayed()
        composeRule.onNodeWithTag("permission_camera").assertIsDisplayed()
        assertEquals(offLabel, statusText("battery"))
        assertEquals(systemLabel, statusText("background"))
        assertEquals(onLabel, statusText("notifications"))
        assertEquals(onLabel, statusText("camera"))

        // External whitelist change (simulates user changing setting in system UI) refreshes in place.
        CollabTestSupport.shell("dumpsys deviceidle whitelist +app.collab")
        val power = context.getSystemService(PowerManager::class.java)!!
        CollabTestSupport.waitFor("battery optimization ignored after shell whitelist") {
            power.isIgnoringBatteryOptimizations(context.packageName)
        }
        composeRule.waitUntil(5_000) { statusText("battery") == onLabel }
        assertEquals(onLabel, statusText("battery"))

        // Manual background row opens App info and Back returns to the same screen.
        composeRule.onNodeWithTag("permission_background").performClick()
        CollabTestSupport.waitFor("system App info activity opens") {
            val dump = CollabTestSupport.shell("dumpsys activity activities")
            val topLine = dump.lineSequence().firstOrNull { it.contains("topResumedActivity=") }.orEmpty()
            topLine.isNotBlank() && !topLine.contains("app.collab")
        }
        CollabTestSupport.shell("input keyevent 4")
        waitForTag("settings_permissions_screen")
        composeRule.onNodeWithTag("permission_battery").assertIsDisplayed()

        composeRule.onNodeWithTag("top_bar_back").performClick()
        waitForTag("settings_screen")
        assertEquals(AppRoute.Settings, vm.uiState.value.route)
    }

    private fun statusText(id: String): String = composeRule
        .onNodeWithTag("permission_state_$id", useUnmergedTree = true)
        .fetchSemanticsNode()
        .config[SemanticsProperties.Text]
        .joinToString("") { it.text }

    private fun waitForTag(tag: String) {
        composeRule.waitUntil(10_000) {
            composeRule.onAllNodesWithTag(tag).fetchSemanticsNodes().isNotEmpty()
        }
        composeRule.waitForIdle()
    }
}
