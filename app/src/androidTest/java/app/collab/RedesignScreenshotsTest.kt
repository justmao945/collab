package app.collab

import android.graphics.Bitmap
import android.os.SystemClock
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.test.junit4.createEmptyComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTextInput
import androidx.lifecycle.ViewModelProvider
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import app.collab.db.TimelineMessageEntity
import app.collab.model.WorkerSummary
import app.collab.model.WorkerUsage
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/** Captures v2 glass surfaces over DEFAULT/MIST/AURORA and the FAB Stop state in both themes. */
@RunWith(AndroidJUnit4::class)
class RedesignScreenshotsTest {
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
        closeScenario()
        runCatching { CollabTestSupport.setNightMode("no") }
        runCatching { runBlocking { app.container.closeForTests() } }
    }

    @Test
    fun glassCardsOverDefaultMistAuroraInLightAndDark() {
        val interiorPixels = mutableListOf<Int>()
        try {
            for ((theme, night) in listOf("light" to "no", "dark" to "yes")) {
                closeScenario()
                CollabTestSupport.setNightMode(night)
                val themePixels = mutableListOf<Int>()
                for (wallpaper in listOf("default", "mist", "aurora")) {
                    closeScenario()
                    seedTimeline(wallpaper)
                    launch()
                    CollabTestSupport.waitFor("workers synced") {
                        viewModel.uiState.value.workers.isNotEmpty()
                    }
                    waitForTag("timeline_task")
                    waitForTag("markdown_text")
                    composeRule.waitForIdle()
                    SystemClock.sleep(600)
                    composeRule.waitForIdle()
                    RedesignScreens.capture("glass_${theme}_${wallpaper}")
                    val row = bounds("timeline_assistant")
                    val screenHeight = bounds("chat_screen").height
                    val sampleY = ((row.bottom - 18f * composeRule.density.density) / screenHeight)
                    val cardPixel = CollabTestSupport.screenshotPixel(0.5f, sampleY)
                    val marginPixel = CollabTestSupport.screenshotPixel(0.01f, sampleY)
                    themePixels += cardPixel
                    if (wallpaper == "default") {
                        assertTrue(
                            "glass tint differs from adjacent background in $theme: " +
                                "card=${Integer.toHexString(cardPixel)} margin=${Integer.toHexString(marginPixel)}",
                            CollabTestSupport.luminance(cardPixel) != CollabTestSupport.luminance(marginPixel),
                        )
                    }
                }
                assertTrue(
                    "glass is translucent over wallpapers in $theme: " +
                        themePixels.joinToString { Integer.toHexString(it) },
                    themePixels.distinct().size >= 2,
                )
                interiorPixels += themePixels
            }
        } finally {
            closeScenario()
            CollabTestSupport.setNightMode("no")
        }
        assertTrue("light and dark glass differ", interiorPixels.distinct().size >= 2)
    }

    @Test
    fun composerStopStateInLightAndDark() {
        for ((theme, night) in listOf("light" to "no", "dark" to "yes")) {
            closeScenario()
            CollabTestSupport.setNightMode(night)
            val kimi = BlockingUiKimiGateway("正在整理完整回答，稍等片刻…")
            assertTrue(runBlocking { app.container.resetForTests(FakeUiNodeGateway(), kimi) })
            runBlocking { app.container.stores!!.settings.saveApiKey("test-key") }
            launch()
            CollabTestSupport.waitFor("key visible") {
                val state = viewModel.uiState.value
                state.providerKeyPresent[state.agentSettings.model.providerId] == true
            }
            composeRule.onNodeWithTag("composer_input").performTextInput("Plan the release")
            composeRule.waitForIdle()
            composeRule.onNodeWithTag("composer_action_button").performClick()
            waitForTag("composer_stop_button")
            CollabTestSupport.waitFor("streaming visible") {
                viewModel.uiState.value.directorActive &&
                    viewModel.uiState.value.streamingText.isNotEmpty()
            }
            composeRule.waitForIdle()
            SystemClock.sleep(400)
            RedesignScreens.capture("composer_stop_state_$theme")
            composeRule.onNodeWithTag("composer_stop_button").performClick()
            CollabTestSupport.waitFor("stopped") { !viewModel.uiState.value.directorActive }
        }
    }

    private fun seedTimeline(wallpaper: String) {
        val gateway = FakeUiNodeGateway().apply {
            workers = listOf(
                WorkerSummary(
                    id = "w-builder",
                    name = "Builder",
                    title = "Builder",
                    projectId = "proj",
                    projectName = "Collab App",
                    profileId = "good",
                    profileName = "Builder",
                    profileRevision = 2,
                    modelAlias = "deepseek-v4.1-flash",
                    modelName = "DeepSeek V4.1 Flash",
                    effort = "high",
                    tier = "good",
                    status = "running",
                    currentActivity = "Refining the composer",
                    createdAt = 1,
                    updatedAt = 2,
                    startedAt = System.currentTimeMillis() - 90_000,
                    elapsedMs = 90_000,
                    usage = WorkerUsage(outputTokensPerSecond = 28.0),
                ),
            )
        }
        assertTrue(runBlocking { app.container.resetForTests(gateway, FakeUiKimiGateway()) })
        runBlocking {
            val stores = app.container.stores!!
            stores.cache.savePaired(CollabTestSupport.pairedNode())
            stores.settings.setWallpaper(wallpaper)
            val dao = stores.database.timelineDao()
            dao.upsert(
                TimelineMessageEntity(
                    id = "g-u1",
                    role = "user",
                    content = "Can you bring the chat surface together?",
                    createdAt = 1,
                    status = "complete",
                ),
            )
            dao.upsert(
                TimelineMessageEntity(
                    id = "g-a1",
                    role = "assistant",
                    content = "Here is the plan:\n\n- Frost the timeline cards\n- Keep the composer quiet",
                    createdAt = 2,
                    status = "complete",
                ),
            )
            dao.upsert(
                TimelineMessageEntity(
                    id = "g-t1",
                    role = "task",
                    kind = "task",
                    content = "",
                    createdAt = 3,
                    status = "running",
                    refId = "w-builder",
                    title = "Builder",
                ),
            )
        }
    }

    private fun launch() {
        val launched = ActivityScenario.launch(MainActivity::class.java)
        scenario = launched
        launched.onActivity { activity ->
            activity.window.clearFlags(android.view.WindowManager.LayoutParams.FLAG_SECURE)
            viewModel = ViewModelProvider(activity)[CollabViewModel::class.java]
        }
        CollabTestSupport.waitFor("ui loaded") { !viewModel.uiState.value.loading }
        composeRule.waitForIdle()
    }

    private fun closeScenario() {
        runCatching { scenario?.close() }
        scenario = null
    }

    private fun bounds(tag: String): Rect =
        composeRule.onNodeWithTag(tag).fetchSemanticsNode().boundsInRoot

    private fun waitForTag(tag: String) {
        composeRule.waitUntil(10_000) {
            composeRule.onAllNodesWithTag(tag).fetchSemanticsNodes().isNotEmpty()
        }
        composeRule.waitForIdle()
    }
}
