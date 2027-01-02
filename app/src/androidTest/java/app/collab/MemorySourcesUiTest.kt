package app.collab

import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertTextEquals
import androidx.compose.ui.test.junit4.createEmptyComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performScrollTo
import androidx.lifecycle.ViewModelProvider
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import app.collab.data.MemoryCandidate
import app.collab.data.MemoryKinds
import app.collab.data.MemoryStore
import app.collab.data.MemoryPutStatus
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/** Verifies MemoryScreen renders distinct source labels for auto, assistant and manual entries. */
@RunWith(AndroidJUnit4::class)
class MemorySourcesUiTest {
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
    fun memoryScreenShowsAutoAssistantAndManualSourceChips() {
        val app = CollabTestSupport.app()
        runBlocking {
            assertTrue(app.container.resetForTests(FakeUiNodeGateway(), FakeUiKimiGateway()))
            val memory = app.container.stores!!.memory
            for (entry in listOf(
                Triple("auto-fact", MemoryStore.SOURCE_AUTO, 5) to "durable build fact",
                Triple("assistant-pref", MemoryStore.SOURCE_ASSISTANT, 3) to "user prefers concise replies",
                Triple("manual-note", MemoryStore.SOURCE_MANUAL, 3) to "user stated project fact",
            )) {
                val (meta, value) = entry
                val result = memory.put(
                    MemoryCandidate(
                        key = meta.first,
                        value = value,
                        kind = MemoryKinds.FACT,
                        importance = meta.third,
                        source = meta.second,
                    ),
                    projectId = null,
                )
                assertEquals(MemoryPutStatus.ACCEPTED, result.status)
            }
        }

        val launched = ActivityScenario.launch(MainActivity::class.java)
        scenario = launched
        lateinit var vm: CollabViewModel
        launched.onActivity { activity ->
            activity.window.clearFlags(android.view.WindowManager.LayoutParams.FLAG_SECURE)
            vm = ViewModelProvider(activity)[CollabViewModel::class.java]
        }
        composeRule.waitForIdle()
        CollabTestSupport.waitFor("ui loaded") { !vm.uiState.value.loading }
        launched.onActivity { vm.navigate(AppRoute.Memory) }

        val context = InstrumentationRegistry.getInstrumentation().targetContext
        composeRule.waitUntil(5_000) {
            composeRule.onAllNodesWithTag("memory_source_global_manual-note", useUnmergedTree = true)
                .fetchSemanticsNodes().size == 1
        }
        for ((key, labelRes) in listOf(
            "auto-fact" to R.string.memory_source_auto,
            "assistant-pref" to R.string.memory_source_assistant,
            "manual-note" to R.string.memory_source_manual,
        )) {
            val expected = context.getString(labelRes)
            composeRule.onNodeWithTag("memory_source_global_$key", useUnmergedTree = true)
                .performScrollTo()
                .assertIsDisplayed()
                .assertTextEquals(expected)
        }
        composeRule.waitForIdle()
        RedesignScreens.capture("memory_sources_chips")
    }
}
