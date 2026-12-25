package app.collab

import android.app.Activity
import android.app.Application
import android.os.Build
import android.os.Bundle
import android.os.ParcelFileDescriptor
import android.os.SystemClock
import android.util.Log
import android.view.accessibility.AccessibilityNodeInfo
import androidx.lifecycle.ViewModelProvider
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import app.collab.web.WebLoadState
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith

/**
 * Verifies on-device that a retained WebView error message is rendered in the active locale and
 * re-localizes after an Android configuration change without discarding the error state.
 */
@RunWith(AndroidJUnit4::class)
class LocalizationUiTest {

    @Test
    fun retainedWebErrorRelocalizesAfterLocaleChange() {
        assumeTrue(
            "Per-app locale switching requires Android 13+",
            Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU,
        )

        shell("cmd locale set-app-locales $PACKAGE_NAME --locales en-US")
        waitFor("en-US app locale applied") {
            shell("cmd locale get-app-locales $PACKAGE_NAME").contains("en-US")
        }

        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            val originalActivity = activityOnMain(scenario)
            waitFor("en-US resources active") {
                originalActivity.resources.configuration.locales[0].language == "en"
            }
            val application = originalActivity.application
            val viewModel = viewModelOf(originalActivity)
            waitFor("initial entries load") { !viewModel.uiState.value.loading }

            onMain { viewModel.onScanned(ERROR_URL) }
            waitFor("WebView error state") {
                viewModel.uiState.value.screen == AppScreen.WEB &&
                    viewModel.webController.loadState is WebLoadState.Error
            }
            val errorBefore = viewModel.webController.loadState as WebLoadState.Error
            val englishError = stringOf(originalActivity, errorBefore.message)
            waitFor("English error visible") {
                visibleTexts().any { it.contains(englishError) }
            }
            val englishTexts = visibleTexts()
            Log.i(TAG, "English error=$englishError visible=$englishTexts")
            assertTrue(englishTexts.any { it.contains("Cannot open this page") })
            assertTrue(englishTexts.any { it.contains("Back to list") })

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
                shell("cmd locale set-app-locales $PACKAGE_NAME --locales zh-CN")
                assertTrue(
                    "activity was not recreated after locale change",
                    recreationLatch.await(20, TimeUnit.SECONDS),
                )
                val chineseActivity = requireNotNull(recreatedActivity.get())
                waitFor("zh-CN resources active") {
                    chineseActivity.resources.configuration.locales[0].language == "zh"
                }
                val recreatedViewModel = viewModelOf(chineseActivity)
                assertSame(viewModel, recreatedViewModel)
                assertEquals(AppScreen.WEB, recreatedViewModel.uiState.value.screen)
                val errorAfter =
                    recreatedViewModel.webController.loadState as? WebLoadState.Error
                assertNotNull(errorAfter)
                assertEquals(errorBefore.message, errorAfter!!.message)

                val chineseError = stringOf(chineseActivity, errorAfter.message)
                assertTrue("Expected localized Chinese error text", chineseError != englishError)
                waitFor("Chinese error visible") {
                    visibleTexts().any { it.contains(chineseError) }
                }
                val chineseTexts = visibleTexts()
                Log.i(TAG, "Chinese error=$chineseError visible=$chineseTexts")
                assertTrue(chineseTexts.any { it.contains("无法打开此页面") })
                assertTrue(chineseTexts.any { it.contains("返回列表") })
                assertTrue(chineseTexts.any { it.contains(chineseError) })
            } finally {
                onMain { application.unregisterActivityLifecycleCallbacks(callbacks) }
                shell("cmd locale set-app-locales $PACKAGE_NAME --locales en-US")
            }
        }
    }

    private fun stringOf(activity: Activity, text: UiText): String =
        activity.getString(text.resId, *text.formatArgs.toTypedArray())

    private fun shell(command: String): String {
        val automation = InstrumentationRegistry.getInstrumentation().uiAutomation
        val descriptor = automation.executeShellCommand(command)
        return ParcelFileDescriptor.AutoCloseInputStream(descriptor).use { stream ->
            stream.readBytes().toString(Charsets.UTF_8)
        }
    }

    private fun visibleTexts(): List<String> {
        val root = InstrumentationRegistry.getInstrumentation().uiAutomation.rootInActiveWindow
        val texts = mutableListOf<String>()
        fun visit(node: AccessibilityNodeInfo?) {
            if (node == null) return
            node.text?.toString()?.takeIf { it.isNotBlank() }?.let { texts += it }
            node.contentDescription?.toString()?.takeIf { it.isNotBlank() }?.let { texts += it }
            for (index in 0 until node.childCount) {
                visit(node.getChild(index))
            }
        }
        visit(root)
        return texts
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
        const val TAG = "LocalizationUiTest"
        const val PACKAGE_NAME = "app.collab"
        const val ERROR_URL = "https://127.0.0.1:1/"
    }
}
