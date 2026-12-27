package app.collab

import androidx.compose.ui.test.assertContentDescriptionEquals
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createEmptyComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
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
        assertTrue(runBlocking { app.container.resetForTests(FakeUiNodeGateway(), FakeUiKimiGateway()) })

        val launched = ActivityScenario.launch(MainActivity::class.java)
        scenario = launched
        val ref = java.util.concurrent.atomic.AtomicReference<CollabViewModel>()
        launched.onActivity { activity ->
            ref.set(ViewModelProvider(activity)[CollabViewModel::class.java])
        }
        val viewModel = requireNotNull(ref.get())
        CollabTestSupport.waitFor("loaded in zh-CN") { !viewModel.uiState.value.loading }
        composeRule.waitForIdle()

        composeRule.onNodeWithText("一个 Collab，一条时间线。").assertIsDisplayed()
        composeRule.onNodeWithTag("composer_functions_button")
            .assertContentDescriptionEquals("打开功能")
        composeRule.onNodeWithTag("composer_functions_button").performClick()
        composeRule.waitUntil(10_000) {
            composeRule.onAllNodesWithTag("function_sheet").fetchSemanticsNodes().isNotEmpty()
        }
        composeRule.onNodeWithText("任务").assertIsDisplayed()
        composeRule.onAllNodesWithText("文档").assertCountEquals(0)
        composeRule.onNodeWithText("设置").assertIsDisplayed()
        composeRule.onNodeWithTag("function_item_settings").performClick()
        composeRule.waitUntil(10_000) {
            composeRule.onAllNodesWithTag("settings_screen").fetchSemanticsNodes().isNotEmpty()
        }
        composeRule.onNodeWithText("智能体节点").assertIsDisplayed()
        composeRule.onNodeWithTag("settings_agent").performClick()
        waitForTag("settings_agents_screen")
        composeRule.onNodeWithText("聊天").assertIsDisplayed()
        composeRule.onNodeWithText("从智能体节点同步").assertIsDisplayed()
    }

    @Test
    fun simplifiedChineseCoversAgentNodeConfigurationSubpages() {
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
        assertTrue(runBlocking { app.container.resetForTests(FakeUiNodeGateway(), FakeUiKimiGateway()) })
        runBlocking {
            app.container.stores!!.cache.savePaired(CollabTestSupport.pairedNode())
        }

        val launched = ActivityScenario.launch(MainActivity::class.java)
        scenario = launched
        val ref = java.util.concurrent.atomic.AtomicReference<CollabViewModel>()
        launched.onActivity { activity ->
            ref.set(ViewModelProvider(activity)[CollabViewModel::class.java])
        }
        val viewModel = requireNotNull(ref.get())
        CollabTestSupport.waitFor("loaded paired node in zh-CN") {
            !viewModel.uiState.value.loading && viewModel.uiState.value.pairedNode != null
        }
        composeRule.waitForIdle()

        composeRule.onNodeWithTag("composer_functions_button").performClick()
        waitForTag("function_sheet")
        composeRule.onNodeWithTag("function_item_settings").performClick()
        waitForTag("settings_screen")
        composeRule.onNodeWithTag("settings_node").performScrollTo().performClick()
        waitForTag("settings_node_screen")
        composeRule.onNodeWithTag("node_projects_row").performScrollTo().assertIsDisplayed()
        composeRule.onNodeWithTag("node_models_row").performScrollTo().assertIsDisplayed()
        composeRule.onNodeWithTag("node_providers_row").performScrollTo().assertIsDisplayed()
        composeRule.onNodeWithTag("node_config_row").performScrollTo().assertIsDisplayed()
        composeRule.onNodeWithTag("node_logs_row").performScrollTo().assertIsDisplayed()

        composeRule.onNodeWithTag("node_projects_row").performScrollTo().performClick()
        waitForTag("node_projects_screen")
        waitForText("还没有项目。")
        composeRule.onNodeWithText("项目").assertIsDisplayed()
        composeRule.onNodeWithTag("top_bar_back").performClick()
        waitForTag("settings_node_screen")

        composeRule.onNodeWithTag("node_config_row").performScrollTo().performClick()
        waitForTag("node_config_screen")
        waitForTag("node_config_node_name")
        composeRule.onNodeWithText("高级限制").performScrollTo().assertIsDisplayed()
        composeRule.onNodeWithText("运行时详情").performScrollTo().assertIsDisplayed()
        composeRule.onNodeWithTag("node_config_runtime_version").performScrollTo().assertIsDisplayed()
        composeRule.onNodeWithTag("node_config_advanced_toggle").performScrollTo().performClick()
        waitForTag("node_config_advanced")
        waitForText("最大活跃子智能体数")
        composeRule.onNodeWithTag("top_bar_back").performClick()
        waitForTag("settings_node_screen")

        composeRule.onNodeWithTag("node_logs_row").performScrollTo().performClick()
        waitForTag("node_logs_screen")
        waitForText("还没有日志。")
        composeRule.onNodeWithText("日志").assertIsDisplayed()
    }

    private fun waitForTag(tag: String) {
        composeRule.waitUntil(10_000) {
            composeRule.onAllNodesWithTag(tag).fetchSemanticsNodes().isNotEmpty()
        }
        composeRule.waitForIdle()
    }

    private fun waitForText(text: String) {
        composeRule.waitUntil(10_000) {
            composeRule.onAllNodesWithText(text, substring = true, useUnmergedTree = true)
                .fetchSemanticsNodes().isNotEmpty()
        }
        composeRule.waitForIdle()
    }
}
