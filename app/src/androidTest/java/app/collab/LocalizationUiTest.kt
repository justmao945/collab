package app.collab

import androidx.compose.ui.test.assertContentDescriptionEquals
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createEmptyComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.lifecycle.ViewModelProvider
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class LocalizationUiTest {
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
        runCatching {
            CollabTestSupport.shell(
                "cmd locale set-app-locales ${CollabTestSupport.PACKAGE_NAME} --locales en-US",
            )
        }
        runBlocking { app.container.closeForTests() }
    }

    @Test
    fun simplifiedChineseResourcesCoverChatAndFunctionSheet() {
        val sdk = InstrumentationRegistry.getInstrumentation().targetContext
            .applicationInfo
            .targetSdkVersion
        assumeTrue("Per-app locale switching requires Android 13+", sdk >= 33)
        CollabTestSupport.shell(
            "cmd locale set-app-locales ${CollabTestSupport.PACKAGE_NAME} --locales zh-CN",
        )
        CollabTestSupport.waitFor("zh-CN app locale applied") {
            CollabTestSupport.shell(
                "cmd locale get-app-locales ${CollabTestSupport.PACKAGE_NAME}",
            ).contains("zh-CN")
        }
        assertTrue(runBlocking { app.container.resetForTests(FakeUiServerGateway(), FakeUiKimiGateway()) })

        val launched = ActivityScenario.launch(MainActivity::class.java)
        scenario = launched
        val ref = java.util.concurrent.atomic.AtomicReference<CollabViewModel>()
        launched.onActivity { activity ->
            ref.set(ViewModelProvider(activity)[CollabViewModel::class.java])
        }
        val viewModel = requireNotNull(ref.get())
        CollabTestSupport.waitFor("loaded in zh-CN") { !viewModel.uiState.value.loading }
        composeRule.waitForIdle()

        composeRule.onNodeWithText("一个超级智能体，一条时间线。").assertIsDisplayed()
        composeRule.onNodeWithTag("composer_action_button")
            .assertContentDescriptionEquals("打开功能")
        composeRule.onNodeWithTag("composer_action_button").performClick()
        composeRule.waitUntil(10_000) {
            composeRule.onAllNodesWithTag("function_sheet").fetchSemanticsNodes().isNotEmpty()
        }
        composeRule.onNodeWithText("任务").assertIsDisplayed()
        composeRule.onNodeWithText("文档").assertIsDisplayed()
        composeRule.onNodeWithText("设置").assertIsDisplayed()
    }
}
