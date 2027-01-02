package app.collab

import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsNotSelected
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.junit4.createEmptyComposeRule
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
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/** Covers the user-controllable parallel child-task limit card and shortened Permissions label. */
@RunWith(AndroidJUnit4::class)
class MaxParallelTasksUiTest {
    @get:Rule
    val composeRule = createEmptyComposeRule()

    private var scenario: ActivityScenario<MainActivity>? = null

    @After
    fun tearDown() {
        runCatching { scenario?.close() }
        scenario = null
        runCatching { runBlocking { CollabTestSupport.app().container.closeForTests() } }
    }

    @Test
    fun parallelLimitSelectorPersistsAndPermissionsRowUsesShortTitle() {
        val app = CollabTestSupport.app()
        runBlocking { assertTrue(app.container.resetForTests(FakeUiNodeGateway(), FakeUiKimiGateway())) }
        val launched = ActivityScenario.launch(MainActivity::class.java)
        scenario = launched
        lateinit var vm: CollabViewModel
        launched.onActivity { activity ->
            activity.window.clearFlags(android.view.WindowManager.LayoutParams.FLAG_SECURE)
            vm = ViewModelProvider(activity)[CollabViewModel::class.java]
        }
        composeRule.waitForIdle()
        CollabTestSupport.waitFor("ui loaded") { !vm.uiState.value.loading }

        launched.onActivity { vm.navigate(AppRoute.ChildAgents) }
        composeRule.onNodeWithTag("max_parallel_tasks_card").assertIsDisplayed()
        composeRule.onNodeWithTag("max_parallel_option_3").assertIsSelected()
        composeRule.onNodeWithTag("max_parallel_option_1").assertIsNotSelected()
        composeRule.onNodeWithTag("max_parallel_option_2").performClick()
        CollabTestSupport.waitFor("max parallel persisted to settings store") {
            runBlocking { app.container.stores!!.settings.getMaxParallelTasks() } == 2 &&
                vm.uiState.value.maxParallelTasks == 2
        }
        composeRule.waitForIdle()
        composeRule.onNodeWithTag("max_parallel_option_2").assertIsSelected()
        composeRule.onNodeWithTag("max_parallel_option_3").assertIsNotSelected()
        RedesignScreens.capture("child_agents_max_parallel_card")

        launched.onActivity { vm.navigate(AppRoute.Settings) }
        composeRule.onNodeWithTag("settings_permissions").performScrollTo().assertIsDisplayed()
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val label = context.getString(R.string.settings_permissions)
        val texts = composeRule.onNodeWithTag("settings_permissions")
            .fetchSemanticsNode().config[SemanticsProperties.Text].map { it.text }
        assertTrue("Expected $label in $texts", label in texts)
    }
}
