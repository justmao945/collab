package app.collab

import android.graphics.Bitmap
import android.os.SystemClock
import androidx.compose.ui.test.junit4.createEmptyComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTextInput
import androidx.lifecycle.ViewModelProvider
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import app.collab.model.NodeInfo
import app.collab.model.ProjectInfo
import java.io.File
import java.io.FileOutputStream
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/** Captures zh-CN + font_scale 1.15 screenshots of the new platform screens into files/screenshots. */
@RunWith(AndroidJUnit4::class)
class PlatformEnhancementsScreenshotTest {
    @get:Rule
    val composeRule = createEmptyComposeRule()

    private lateinit var app: CollabApplication
    private lateinit var viewModel: CollabViewModel
    private var scenario: ActivityScenario<MainActivity>? = null

    @Before
    fun setUp() {
        app = CollabTestSupport.app()
        CollabTestSupport.grantPermissions()
        CollabTestSupport.shell("settings put system font_scale 1.15")
        CollabTestSupport.shell(
            "cmd locale set-app-locales ${CollabTestSupport.PACKAGE_NAME} --locales zh-CN",
        )
        CollabTestSupport.waitFor("app locale zh-CN") {
            CollabTestSupport.shell(
                "cmd locale get-app-locales ${CollabTestSupport.PACKAGE_NAME}",
            ).contains("zh-CN")
        }
        SystemClock.sleep(600)
    }

    @After
    fun tearDown() {
        runCatching { scenario?.close() }
        scenario = null
        runCatching { runBlocking { app.container.stores?.settings?.setAppLockEnabled(false) } }
        runCatching { app.container.appLockController.setEnabled(false) }
        runCatching { runBlocking { app.container.closeForTests() } }
        CollabTestSupport.shell("settings put system font_scale 1.0")
        CollabTestSupport.shell(
            "cmd locale set-app-locales ${CollabTestSupport.PACKAGE_NAME} --locales en-US",
        )
        SystemClock.sleep(300)
    }

    @Test
    fun capturePasteAboutDiagnosticsAndAppLock() {
        val gateway = FakeUiNodeGateway().apply {
            nodeInfo = NodeInfo(
                nodeId = CollabTestSupport.TEST_NODE_ID,
                nodeName = "Test Node",
                version = "0.2.0",
                startedAt = "2026-01-01T00:00:00Z",
            )
            projects = listOf(ProjectInfo("fixture", "Fixture", "/work", 0))
        }
        runBlocking {
            app.container.resetForTests(gateway, FakeUiKimiGateway())
            app.container.stores!!.cache.savePaired(CollabTestSupport.pairedNode())
        }
        launch()
        runOnMain { viewModel.navigate(AppRoute.Settings) }
        waitForTag("settings_screen")
        waitForTag("settings_about")
        capture("platform_settings")

        composeRule.onNodeWithTag("settings_about").performScrollTo().performClick()
        waitForTag("about_screen")
        composeRule.waitUntil(10_000) {
            composeRule.onAllNodesWithTag(
                "about_node_version_${CollabTestSupport.TEST_NODE_ID}",
            ).fetchSemanticsNodes().isNotEmpty()
        }
        capture("platform_about")

        composeRule.onNodeWithTag("about_diagnostics_button").performScrollTo().performClick()
        waitForTag("diag_report")
        SystemClock.sleep(400)
        capture("platform_diagnostics")
        composeRule.onNodeWithTag("diag_close_button").performClick()
        composeRule.waitForIdle()

        runOnMain { viewModel.navigate(AppRoute.PairScanner) }
        waitForTag("pair_scanner_screen")
        composeRule.onNodeWithTag("pair_paste_open").performClick()
        waitForTag("pair_paste_input")
        composeRule.onNodeWithTag("pair_paste_input").performTextInput("invalid-code")
        composeRule.onNodeWithTag("pair_paste_submit").performClick()
        waitForTag("pair_paste_error")
        capture("platform_pair_paste")

        runOnMain { viewModel.navigate(AppRoute.Settings) }
        waitForTag("settings_screen")
        composeRule.onNodeWithTag("applock_switch").performScrollTo().performClick()
        CollabTestSupport.waitFor("app lock enabled") {
            runBlocking { app.container.stores?.settings?.getAppLockEnabled() == true }
        }
        closeScenario()
        launch(attachViewModel = false)
        waitForTag("applock_screen")
        capture("platform_applock")
    }

    private fun launch(attachViewModel: Boolean = true) {
        val launched = ActivityScenario.launch(MainActivity::class.java)
        scenario = launched
        launched.onActivity { activity ->
            activity.window.clearFlags(android.view.WindowManager.LayoutParams.FLAG_SECURE)
            viewModel = ViewModelProvider(activity)[CollabViewModel::class.java]
        }
        if (attachViewModel) {
            CollabTestSupport.waitFor("ui loaded") { !viewModel.uiState.value.loading }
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

    private fun capture(name: String) {
        composeRule.waitForIdle()
        SystemClock.sleep(350)
        InstrumentationRegistry.getInstrumentation().waitForIdleSync()
        val bitmap = InstrumentationRegistry.getInstrumentation().uiAutomation.takeScreenshot()
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val dir = File(context.getExternalFilesDir(null) ?: context.filesDir, "screenshots")
        dir.mkdirs()
        FileOutputStream(File(dir, "$name.png")).use { out ->
            bitmap.compress(Bitmap.CompressFormat.PNG, 100, out)
        }
    }
}
