package app.collab

import androidx.compose.ui.test.assertContentDescriptionEquals
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertTextEquals
import androidx.compose.ui.test.junit4.createEmptyComposeRule
import androidx.compose.ui.test.longClick
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTouchInput
import androidx.lifecycle.ViewModelProvider
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import app.collab.provider.ProviderUsage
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
            CollabTestSupport.waitFor("app locale reset to en-US") {
                CollabTestSupport.shell(
                    "cmd locale get-app-locales ${CollabTestSupport.PACKAGE_NAME}",
                ).contains("en-US")
            }
        }
        runBlocking { app.container.closeForTests() }
    }

    @Test
    fun simplifiedChineseResourcesCoverChatFunctionSheetAndReadOnlyAgents() {
        enableChinese()
        val kimi = FakeUiKimiGateway().apply {
            providerUsageResponder = { _, _ -> ProviderUsage(emptyList()) }
        }
        assertTrue(runBlocking { app.container.resetForTests(FakeUiNodeGateway(), kimi) })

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
        composeRule.onNodeWithTag("composer_action_button").performTouchInput { longClick() }
        waitForTag("context_detail_panel")
        composeRule.waitForIdle()
        composeRule.onNodeWithText("Kimi Code · Kimi K3.1 Pro").assertIsDisplayed()
        composeRule.onNodeWithText("发送一条消息后显示用量").assertIsDisplayed()
        composeRule.onNodeWithTag("context_detail_usage_caption")
            .assertTextEquals("发送一条消息后显示用量")
        composeRule.onNodeWithTag("context_detail_percent").assertTextEquals("—")
        assertTrue(
            "quota eyebrow row is removed",
            composeRule.onAllNodesWithTag("context_detail_limits", useUnmergedTree = true)
                .fetchSemanticsNodes().isEmpty(),
        )
        composeRule.onNodeWithTag("context_detail_scrim").performClick()
        waitForTagGone("context_detail_panel")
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
        waitForTag("settings_screen")
        composeRule.onNodeWithText("能力").assertIsDisplayed()
        composeRule.onNodeWithText("壁纸").assertIsDisplayed()

        // Settings -> Agents holds the Chat card and the read-only built-in child agent card.
        composeRule.onNodeWithText("聊天 + 子智能体").assertIsDisplayed()
        composeRule.onNodeWithTag("settings_agent").performClick()
        waitForTag("settings_agents_screen")
        composeRule.onNodeWithText("聊天").assertIsDisplayed()
        composeRule.onNodeWithText("日常对话、任务协调与子智能体调度").assertIsDisplayed()
        composeRule.onNodeWithText("统一选择一个智能体").assertIsDisplayed()
        composeRule.onNodeWithTag("agent_row_children").performClick()
        waitForTag("settings_child_agents_screen")
        composeRule.onNodeWithText("请在「能力」中配对节点以加载其子智能体档位。").assertIsDisplayed()
        composeRule.onNodeWithTag("top_bar_back").performClick()
        waitForTag("settings_agents_screen")
        composeRule.onNodeWithTag("top_bar_back").performClick()
        waitForTag("settings_screen")

        // Models is providers-only again; no duplicate Chat card there.
        composeRule.onNodeWithTag("settings_large_models").performClick()
        waitForTag("large_models_screen")
        assertTrue(
            composeRule.onAllNodesWithTag("agent_row_director").fetchSemanticsNodes().isEmpty(),
        )
    }

    @Test
    fun simplifiedChineseCoversReadOnlyAgentNodeScreen() {
        enableChinese()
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
            !viewModel.uiState.value.loading && viewModel.uiState.value.pairedNodes.isNotEmpty()
        }
        composeRule.waitForIdle()

        composeRule.onNodeWithTag("composer_functions_button").performClick()
        waitForTag("function_sheet")
        composeRule.onNodeWithTag("function_item_settings").performClick()
        waitForTag("settings_screen")
        composeRule.onNodeWithTag("settings_node").performScrollTo().performClick()
        waitForTag("settings_node_screen")
        composeRule.onNodeWithText("能力").assertIsDisplayed()
        composeRule.onNodeWithTag("node_sync_state_${CollabTestSupport.TEST_NODE_ID}").assertIsDisplayed()
        assertTrue(
            "Sync now must be removed from Capabilities",
            composeRule.onAllNodesWithText("立即同步").fetchSemanticsNodes().isEmpty(),
        )
        composeRule.onNodeWithTag("node_rescan_${CollabTestSupport.TEST_NODE_ID}").performScrollTo().assertIsDisplayed()
        composeRule.onNodeWithTag("node_unpair_${CollabTestSupport.TEST_NODE_ID}").performScrollTo().assertIsDisplayed()
        composeRule.onNodeWithText("取消配对").assertIsDisplayed()
        composeRule.onAllNodesWithText("此应用只显示只读能力", substring = true)
            .fetchSemanticsNodes().isNotEmpty()
        composeRule.onAllNodesWithText("上次同步", substring = true)
            .fetchSemanticsNodes().isNotEmpty()
        assertTrue(
            "Capabilities must not display child-agent catalog/count content",
            listOf(
                "child_agent_group_builtin",
                "child_agent_group_omp",
                "child_agent_group_tier_small",
                "capabilities_agents_empty",
            ).all { tag ->
                composeRule.onAllNodesWithTag(tag).fetchSemanticsNodes().isEmpty()
            } &&
                composeRule.onAllNodesWithText("个子智能体", substring = true).fetchSemanticsNodes().isEmpty() &&
                composeRule.onAllNodesWithText("Small Worker").fetchSemanticsNodes().isEmpty(),
        )
        assertTrue(
            "Visible old Agent Node wording must be gone",
            composeRule.onAllNodesWithText("智能体节点", substring = true).fetchSemanticsNodes().isEmpty(),
        )

        // Removed Node config subpages must not be reachable or referenced.
        assertTrue(
            listOf(
                "node_projects_row", "node_models_row", "node_providers_row",
                "node_config_row", "node_devices_row", "node_logs_row",
            ).all { tag -> composeRule.onAllNodesWithTag(tag).fetchSemanticsNodes().isEmpty() },
        )
    }

    private fun enableChinese() {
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
    }

    private fun waitForTag(tag: String) {
        composeRule.waitUntil(10_000) {
            composeRule.onAllNodesWithTag(tag).fetchSemanticsNodes().isNotEmpty()
        }
        composeRule.waitForIdle()
    }

    private fun waitForTagGone(tag: String) {
        composeRule.waitUntil(10_000) {
            composeRule.onAllNodesWithTag(tag).fetchSemanticsNodes().isEmpty()
        }
        composeRule.waitForIdle()
    }
}
