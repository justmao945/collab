package app.collab

import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.junit4.createEmptyComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.lifecycle.ViewModelProvider
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import app.collab.model.WallpaperIds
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
class WallpaperUiTest {
    @get:Rule
    val composeRule = createEmptyComposeRule()

    private lateinit var app: CollabApplication
    private var scenario: ActivityScenario<MainActivity>? = null
    private lateinit var viewModel: CollabViewModel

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

    @Test
    fun wallpaperSettingsShowsPresetsAndPersistsSelection() {
        assertTrue(runBlocking { app.container.resetForTests(FakeUiNodeGateway(), FakeUiKimiGateway()) })
        val launched = ActivityScenario.launch(MainActivity::class.java)
        scenario = launched
        val ref = AtomicReference<CollabViewModel>()
        launched.onActivity { activity ->
            ref.set(ViewModelProvider(activity)[CollabViewModel::class.java])
        }
        viewModel = requireNotNull(ref.get())
        CollabTestSupport.waitFor("chat loaded") { !viewModel.uiState.value.loading }
        composeRule.waitForIdle()

        composeRule.onNodeWithTag("composer_functions_button").performClick()
        composeRule.waitUntil(10_000) {
            composeRule.onAllNodesWithTag("function_sheet").fetchSemanticsNodes().isNotEmpty()
        }
        composeRule.onNodeWithTag("function_item_settings").performClick()
        composeRule.waitUntil(10_000) {
            composeRule.onAllNodesWithTag("settings_screen").fetchSemanticsNodes().isNotEmpty()
        }
        composeRule.onNodeWithTag("settings_wallpaper").assertIsDisplayed().performClick()
        composeRule.waitUntil(10_000) {
            composeRule.onAllNodesWithTag("settings_wallpaper_screen").fetchSemanticsNodes().isNotEmpty()
        }
        composeRule.onNodeWithText("Wallpaper").assertIsDisplayed()
        composeRule.onNodeWithText("Choose a preset or device image for the chat background").assertIsDisplayed()
        for (label in listOf("Default", "Mist", "Sunset", "Forest", "Aurora", "Drift", "Device image")) {
            composeRule.onNodeWithText(label).assertExists()
        }
        composeRule.onNodeWithTag("wallpaper_tile_default").assertIsSelected()
        assertTrue(composeRule.onAllNodesWithTag("wallpaper_selected_default", useUnmergedTree = true).fetchSemanticsNodes().isNotEmpty())

        composeRule.onNodeWithTag("wallpaper_tile_sunset").performScrollTo().performClick()
        CollabTestSupport.waitFor("sunset selected") { viewModel.uiState.value.wallpaper == WallpaperIds.SUNSET }
        composeRule.onNodeWithTag("wallpaper_tile_sunset").assertIsSelected()
        assertTrue(composeRule.onAllNodesWithTag("wallpaper_selected_sunset", useUnmergedTree = true).fetchSemanticsNodes().isNotEmpty())
        assertTrue(composeRule.onAllNodesWithTag("wallpaper_selected_default", useUnmergedTree = true).fetchSemanticsNodes().isEmpty())

        composeRule.onNodeWithTag("wallpaper_tile_mist").performScrollTo().performClick()
        CollabTestSupport.waitFor("mist selected") { viewModel.uiState.value.wallpaper == WallpaperIds.MIST }
        composeRule.onNodeWithTag("wallpaper_tile_mist").assertIsSelected()

        composeRule.onNodeWithTag("wallpaper_tile_default").performScrollTo().performClick()
        CollabTestSupport.waitFor("default selected") { viewModel.uiState.value.wallpaper == WallpaperIds.DEFAULT }
        composeRule.onNodeWithTag("wallpaper_tile_default").assertIsSelected()

        composeRule.onNodeWithTag("wallpaper_tile_forest").performScrollTo().performClick()
        CollabTestSupport.waitFor("forest selected") { viewModel.uiState.value.wallpaper == WallpaperIds.FOREST }
        composeRule.onNodeWithTag("top_bar_back").performClick()
        CollabTestSupport.waitFor("returned to settings") {
            composeRule.onAllNodesWithTag("settings_screen").fetchSemanticsNodes().isNotEmpty()
        }
        composeRule.onNodeWithText("Forest").assertIsDisplayed()
        assertEquals(WallpaperIds.FOREST, runBlocking { app.container.stores!!.settings.getWallpaper() })
    }
}
