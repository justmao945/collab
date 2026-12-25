package app.collab

import android.app.Activity
import android.app.Application
import android.os.Build
import android.os.Bundle
import android.os.SystemClock
import android.util.Log
import android.view.WindowManager
import android.webkit.WebView
import androidx.lifecycle.ViewModelProvider
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import androidx.webkit.WebSettingsCompat
import androidx.webkit.WebViewFeature
import app.collab.web.WebLoadState
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith

/**
 * Verifies observable system light/dark behavior for Compose chrome and WebView content.
 * Screenshots are used only after the test clears FLAG_SECURE on the test activity instance so
 * pixel assertions observe actual rendered colors; production keeps FLAG_SECURE enabled.
 */
@RunWith(AndroidJUnit4::class)
class ThemeUiTest {

    private var originalNightMode = "no"

    @Before
    fun rememberNightMode() {
        originalNightMode = readNightMode()
    }

    @After
    fun restoreNightMode() {
        shell("cmd uimode night $originalNightMode")
    }

    @Test
    fun appChromeFollowsSystemThemeAcrossConfigurationChange() {
        setNightMode("yes")
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            val originalActivity = activityOnMain(scenario)
            val application = originalActivity.application
            onMain { originalActivity.window.clearFlags(WindowManager.LayoutParams.FLAG_SECURE) }
            val viewModel = viewModelOf(originalActivity)
            waitFor("initial entries load") { !viewModel.uiState.value.loading }

            waitForPixel("dark app bar", 0.5f, 0.08f) { luminance(it) < 80 }
            onMain { viewModel.onScanned(ERROR_URL) }
            waitFor("WebView error screen") {
                viewModel.uiState.value.screen == AppScreen.WEB &&
                    viewModel.webController.loadState is WebLoadState.Error
            }
            waitForPixel("dark error background", 0.1f, 0.5f) { luminance(it) < 80 }
            val webViewBefore = viewModel.webController.webView

            val recreatedActivity = recreateActivity(
                application = application,
                originalActivity = originalActivity,
                change = { shell("cmd uimode night no") },
            )
            waitFor("light activity configuration") { !isNight(recreatedActivity) }
            val recreatedViewModel = viewModelOf(recreatedActivity)
            assertSame(viewModel, recreatedViewModel)
            assertSame(viewModel.webController, recreatedViewModel.webController)
            assertSame(webViewBefore, recreatedViewModel.webController.webView)
            assertEquals(AppScreen.WEB, recreatedViewModel.uiState.value.screen)
            assertTrue(recreatedViewModel.webController.loadState is WebLoadState.Error)

            onMain { recreatedActivity.window.clearFlags(WindowManager.LayoutParams.FLAG_SECURE) }
            waitForPixel("light error background", 0.1f, 0.5f) { luminance(it) > 180 }
            waitForPixel("light app bar", 0.5f, 0.08f) { luminance(it) > 180 }
        }
    }

    @Test
    fun retainedWebViewFollowsSystemThemeWithoutReloading() {
        setNightMode("yes")
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            val originalActivity = activityOnMain(scenario)
            val application = originalActivity.application
            onMain { originalActivity.window.clearFlags(WindowManager.LayoutParams.FLAG_SECURE) }
            val viewModel = viewModelOf(originalActivity)
            waitFor("initial entries load") { !viewModel.uiState.value.loading }

            onMain { viewModel.onScanned(WEB_ENTRY_URL) }
            waitFor("WebView entry selected") {
                val state = viewModel.uiState.value
                state.screen == AppScreen.WEB && state.currentEntryId != null
            }
            val controller = viewModel.webController
            waitFor("WebView load started") { controller.loadedEntryId != null }
            val webView = controller.webView
            waitFor("WebView attached") {
                var attached = false
                onMain { attached = webView.isAttachedToWindow }
                attached
            }
            loadLocalPage(webView, PREFERS_DARK_HTML)
            waitFor("prefers page loaded") {
                evaluateJavascript(webView, "document.readyState").contains("complete")
            }
            waitFor("dark prefers-color-scheme") {
                evaluateJavascript(
                    webView,
                    "matchMedia('(prefers-color-scheme: dark)').matches",
                ).contains("true")
            }
            assertEquals("rgb(18, 18, 18)", computedBodyBackground(webView))
            waitForPixel("dark themed web content", 0.5f, 0.5f) { luminance(it) < 80 }
            if (supportsAlgorithmicDarkening()) {
                assertTrue(algorithmicDarkeningAllowed(webView))
            }

            // A page without its own dark styling is algorithmically darkened on supported WebViews.
            loadLocalPage(webView, AUTHOR_WHITE_HTML)
            waitFor("author white page loaded") {
                evaluateJavascript(webView, "document.readyState").contains("complete")
            }
            if (supportsAlgorithmicDarkening()) {
                waitForPixel("algorithmically darkened page", 0.5f, 0.5f) { luminance(it) < 80 }
            }

            loadLocalPage(webView, PREFERS_DARK_HTML)
            waitFor("prefers page reloaded") {
                evaluateJavascript(webView, "document.readyState").contains("complete")
            }
            onMain {
                webView.evaluateJavascript("window.__collabThemeMarker = 'retained'; 'ok'") {}
            }
            waitFor("page marker set") {
                evaluateJavascript(webView, "String(window.__collabThemeMarker)")
                    .contains("retained")
            }

            val recreatedActivity = recreateActivity(
                application = application,
                originalActivity = originalActivity,
                change = { shell("cmd uimode night no") },
            )
            waitFor("light activity configuration") { !isNight(recreatedActivity) }
            val recreatedViewModel = viewModelOf(recreatedActivity)
            assertSame(viewModel, recreatedViewModel)
            assertSame(controller, recreatedViewModel.webController)
            assertSame(webView, recreatedViewModel.webController.webView)
            onMain { recreatedActivity.window.clearFlags(WindowManager.LayoutParams.FLAG_SECURE) }

            waitFor("light prefers-color-scheme") {
                !evaluateJavascript(
                    webView,
                    "matchMedia('(prefers-color-scheme: dark)').matches",
                ).contains("true")
            }
            assertEquals("rgb(255, 255, 255)", computedBodyBackground(webView))
            assertTrue(
                "page was reloaded instead of updating in place",
                evaluateJavascript(webView, "String(window.__collabThemeMarker)")
                    .contains("retained"),
            )
            if (supportsAlgorithmicDarkening()) {
                assertFalse(algorithmicDarkeningAllowed(webView))
            }
            waitForPixel("light themed web content", 0.5f, 0.5f) { luminance(it) > 180 }

            // Plain author-white content stays light after the setting is refreshed.
            loadLocalPage(webView, AUTHOR_WHITE_HTML)
            waitFor("author white page reloaded") {
                evaluateJavascript(webView, "document.readyState").contains("complete")
            }
            waitForPixel("light author white page", 0.5f, 0.5f) { luminance(it) > 180 }
        }
    }

    @Test
    fun freshLaunchInLightModeUsesLightChromeAndPrefersColorScheme() {
        setNightMode("no")
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            val activity = activityOnMain(scenario)
            onMain { activity.window.clearFlags(WindowManager.LayoutParams.FLAG_SECURE) }
            val viewModel = viewModelOf(activity)
            waitFor("initial entries load") { !viewModel.uiState.value.loading }
            waitForPixel("light app bar", 0.5f, 0.08f) { luminance(it) > 180 }

            onMain { viewModel.onScanned(WEB_ENTRY_URL) }
            waitFor("WebView entry selected") {
                val state = viewModel.uiState.value
                state.screen == AppScreen.WEB && state.currentEntryId != null
            }
            val controller = viewModel.webController
            waitFor("WebView load started") { controller.loadedEntryId != null }
            val webView = controller.webView
            waitFor("WebView attached") {
                var attached = false
                onMain { attached = webView.isAttachedToWindow }
                attached
            }
            loadLocalPage(webView, PREFERS_DARK_HTML)
            waitFor("prefers page loaded") {
                evaluateJavascript(webView, "document.readyState").contains("complete")
            }
            waitFor("light prefers-color-scheme") {
                !evaluateJavascript(
                    webView,
                    "matchMedia('(prefers-color-scheme: dark)').matches",
                ).contains("true")
            }
            assertEquals("rgb(255, 255, 255)", computedBodyBackground(webView))
            waitForPixel("light web content", 0.5f, 0.5f) { luminance(it) > 180 }
        }
    }

    private fun recreateActivity(
        application: Application,
        originalActivity: MainActivity,
        change: () -> Unit,
    ): MainActivity {
        val recreationLatch = CountDownLatch(1)
        val recreatedActivity = AtomicReference<MainActivity?>()
        val callbacks = object : Application.ActivityLifecycleCallbacks {
            override fun onActivityCreated(activity: Activity, savedInstanceState: Bundle?) = Unit

            override fun onActivityStarted(activity: Activity) = Unit

            override fun onActivityResumed(activity: Activity) {
                if (activity is MainActivity && activity !== originalActivity &&
                    recreatedActivity.compareAndSet(null, activity)
                ) {
                    recreationLatch.countDown()
                }
            }

            override fun onActivityPaused(activity: Activity) = Unit

            override fun onActivityStopped(activity: Activity) = Unit

            override fun onActivitySaveInstanceState(activity: Activity, outState: Bundle) = Unit

            override fun onActivityDestroyed(activity: Activity) = Unit
        }
        onMain { application.registerActivityLifecycleCallbacks(callbacks) }
        try {
            change()
            assertTrue(
                "activity was not recreated after theme change",
                recreationLatch.await(20, TimeUnit.SECONDS),
            )
            return requireNotNull(recreatedActivity.get())
        } finally {
            onMain { application.unregisterActivityLifecycleCallbacks(callbacks) }
        }
    }

    private fun loadLocalPage(webView: WebView, html: String) {
        onMain {
            webView.stopLoading()
            webView.loadDataWithBaseURL("https://example.test/", html, "text/html", "UTF-8", null)
        }
    }

    private fun computedBodyBackground(webView: WebView): String {
        return evaluateJavascript(webView, "getComputedStyle(document.body).backgroundColor")
            .trim('"')
    }

    private fun supportsAlgorithmicDarkening(): Boolean {
        return Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            WebViewFeature.isFeatureSupported(WebViewFeature.ALGORITHMIC_DARKENING)
    }

    private fun algorithmicDarkeningAllowed(webView: WebView): Boolean {
        val result = AtomicReference<Boolean>()
        onMain { result.set(WebSettingsCompat.isAlgorithmicDarkeningAllowed(webView.settings)) }
        return result.get()
    }

    private fun waitForPixel(
        description: String,
        xFraction: Float,
        yFraction: Float,
        predicate: (Int) -> Boolean,
    ) {
        waitFor(description) {
            runCatching {
                val bitmap = InstrumentationRegistry.getInstrumentation().uiAutomation.takeScreenshot()
                val x = (bitmap.width * xFraction).toInt().coerceIn(0, bitmap.width - 1)
                val y = (bitmap.height * yFraction).toInt().coerceIn(0, bitmap.height - 1)
                predicate(bitmap.getPixel(x, y))
            }.getOrDefault(false)
        }
    }

    private fun luminance(color: Int): Int {
        val red = (color shr 16) and 0xFF
        val green = (color shr 8) and 0xFF
        val blue = color and 0xFF
        return (299 * red + 587 * green + 114 * blue) / 1000
    }

    private fun readNightMode(): String {
        val output = shell("cmd uimode night")
        Log.i(TAG, "current night mode: $output")
        return output.substringAfter("Night mode:", "no").trim().lowercase().ifBlank { "no" }
    }

    private fun setNightMode(mode: String) {
        shell("cmd uimode night $mode")
        waitFor("night mode $mode applied") {
            readNightMode().contains(mode, ignoreCase = true)
        }
        SystemClock.sleep(1500)
    }

    private fun isNight(activity: Activity): Boolean {
        return (activity.resources.configuration.uiMode and 0x30) == 0x20
    }

    private fun evaluateJavascript(webView: WebView, script: String): String {
        val result = AtomicReference<String?>()
        val latch = CountDownLatch(1)
        onMain {
            webView.evaluateJavascript(script) { value ->
                result.set(value)
                latch.countDown()
            }
        }
        assertTrue("JavaScript evaluation timed out", latch.await(5, TimeUnit.SECONDS))
        return result.get().orEmpty()
    }

    private fun shell(command: String): String {
        val automation = InstrumentationRegistry.getInstrumentation().uiAutomation
        val descriptor = automation.executeShellCommand(command)
        return android.os.ParcelFileDescriptor.AutoCloseInputStream(descriptor).use { stream ->
            stream.readBytes().toString(Charsets.UTF_8)
        }
    }

    private fun activityOnMain(scenario: ActivityScenario<MainActivity>): MainActivity {
        val ref = AtomicReference<MainActivity>()
        scenario.onActivity { ref.set(it) }
        return requireNotNull(ref.get())
    }

    private fun viewModelOf(activity: MainActivity): CollabViewModel {
        val ref = AtomicReference<CollabViewModel>()
        onMain { ref.set(ViewModelProvider(activity)[CollabViewModel::class.java]) }
        return requireNotNull(ref.get())
    }

    private fun waitFor(description: String, condition: () -> Boolean) {
        val deadline = SystemClock.uptimeMillis() + 30_000L
        while (SystemClock.uptimeMillis() < deadline) {
            if (condition()) return
            SystemClock.sleep(100L)
        }
        assertTrue("Timed out waiting for $description", condition())
    }

    private fun onMain(block: () -> Unit) {
        InstrumentationRegistry.getInstrumentation().runOnMainSync(block)
    }

    private companion object {
        const val TAG = "ThemeUiTest"
        const val ERROR_URL = "https://127.0.0.1:1/"
        const val WEB_ENTRY_URL = "https://10.255.255.1/"

        const val PREFERS_DARK_HTML =
            "<!doctype html><html><head><meta name=\"color-scheme\" content=\"dark light\">" +
                "<style>body{margin:0;background:#ffffff;color:#000000}" +
                "@media (prefers-color-scheme: dark){body{background:#121212;color:#eeeeee}}" +
                "</style></head><body>theme test</body></html>"

        const val AUTHOR_WHITE_HTML =
            "<!doctype html><html><head><title>Author white</title>" +
                "<style>body{margin:0;background:#ffffff;color:#000000}</style>" +
                "</head><body>author white page</body></html>"
    }
}
