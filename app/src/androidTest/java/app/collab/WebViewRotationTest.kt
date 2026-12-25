package app.collab

import android.app.Activity
import android.app.Application
import android.content.pm.ActivityInfo
import android.content.res.Configuration
import android.os.Bundle
import android.os.SystemClock
import android.webkit.WebView
import androidx.lifecycle.ViewModelProvider
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import app.collab.web.WebLoadState
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference
import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

/**
 * Verifies that a configuration change reuses the ViewModel-retained WebView without reloading
 * the current page. The marker page is loaded locally so the test does not depend on network.
 */
@RunWith(AndroidJUnit4::class)
class WebViewRotationTest {

    @Test
    fun rotationRetainsSameWebViewAndPageState() {
        val marker = "collab-rotation-marker"

        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            val originalActivity = activityOnMain(scenario)
            val application = originalActivity.application
            val viewModel = viewModelOf(originalActivity)
            waitFor("initial entries load") { !viewModel.uiState.value.loading }

            onMain { viewModel.onScanned(ENTRY_URL) }
            waitFor("entry selection") {
                val state = viewModel.uiState.value
                state.screen == AppScreen.WEB && state.currentEntryId != null
            }
            val entryId = requireNotNull(viewModel.uiState.value.currentEntryId)
            val controller = viewModel.webController
            waitFor("entry load started") { controller.loadedEntryId == entryId }

            val webView = controller.webView
            onMain {
                webView.stopLoading()
                webView.loadDataWithBaseURL(
                    ENTRY_URL,
                    "<!doctype html><html><head><title>Rotation marker</title></head>" +
                        "<body>marker</body></html>",
                    "text/html",
                    "UTF-8",
                    null,
                )
            }
            waitFor("marker page ready") {
                evaluateJavascript(webView, "document.readyState").contains("complete")
            }
            onMain {
                webView.evaluateJavascript(
                    "window.__collabRotationMarker = '$marker'; 'ok'",
                ) {}
            }
            waitFor("marker set") {
                evaluateJavascript(webView, "String(window.__collabRotationMarker)")
                    .contains(marker)
            }

            var targetOrientation = ActivityInfo.SCREEN_ORIENTATION_LANDSCAPE
            onMain {
                targetOrientation =
                    if (originalActivity.resources.configuration.orientation ==
                        Configuration.ORIENTATION_LANDSCAPE
                    ) {
                        ActivityInfo.SCREEN_ORIENTATION_PORTRAIT
                    } else {
                        ActivityInfo.SCREEN_ORIENTATION_LANDSCAPE
                    }
            }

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
                onMain { originalActivity.requestedOrientation = targetOrientation }
                assertTrue(
                    "activity was not recreated after rotation",
                    recreationLatch.await(20, TimeUnit.SECONDS),
                )
                val rotatedActivity = requireNotNull(recreatedActivity.get())

                val rotatedViewModel = viewModelOf(rotatedActivity)
                assertSame(viewModel, rotatedViewModel)
                assertSame(controller, rotatedViewModel.webController)
                assertSame(webView, rotatedViewModel.webController.webView)
                assertEquals(entryId, rotatedViewModel.webController.loadedEntryId)
                assertEquals(0, rotatedViewModel.webController.webViewInstance)

                waitFor("retained WebView attached to rotated activity") {
                    var attached = false
                    onMain { attached = webView.isAttachedToWindow }
                    attached
                }
                val markerAfterRotation =
                    evaluateJavascript(webView, "String(window.__collabRotationMarker)")
                assertTrue(
                    "page state was lost after rotation: $markerAfterRotation",
                    markerAfterRotation.contains(marker),
                )
                assertTrue(
                    rotatedViewModel.webController.loadState !is WebLoadState.Loading,
                )
            } finally {
                onMain { application.unregisterActivityLifecycleCallbacks(callbacks) }
            }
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

    private fun waitFor(description: String, condition: () -> Boolean) {
        val deadline = SystemClock.uptimeMillis() + 20_000L
        while (SystemClock.uptimeMillis() < deadline) {
            if (condition()) return
            SystemClock.sleep(50L)
        }
        assertTrue("Timed out waiting for $description", condition())
    }

    private fun onMain(block: () -> Unit) {
        InstrumentationRegistry.getInstrumentation().runOnMainSync(block)
    }

    private companion object {
        const val ENTRY_URL = "https://127.0.0.1/"
    }
}
