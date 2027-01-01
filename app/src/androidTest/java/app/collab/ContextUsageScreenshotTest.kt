package app.collab
import android.graphics.Bitmap
import android.os.Build
import android.os.SystemClock
import android.view.WindowManager
import androidx.compose.ui.semantics.ProgressBarRangeInfo
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertTextContains
import androidx.compose.ui.test.assertTextEquals
import androidx.compose.ui.test.junit4.createEmptyComposeRule
import androidx.compose.ui.test.longClick
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.performTouchInput
import androidx.lifecycle.ViewModelProvider
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import app.collab.model.AgentSettings
import app.collab.model.ModelCompletion
import app.collab.model.TokenUsage
import app.collab.provider.ProviderCatalog
import app.collab.provider.ProviderQuota
import app.collab.provider.ProviderQuotaWindow
import app.collab.provider.ProviderUsage
import app.collab.provider.ProviderUsageLimit
import java.io.File
import java.io.FileOutputStream
import java.time.Instant
import kotlin.math.abs
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
/**
 * Deterministic zh-CN light-theme visual captures for the context breakdown sheet: usage with a
 * rate-limited quota row, no usage with no quota block, and no usage with quota rows.
 */
@RunWith(AndroidJUnit4::class)
class ContextUsageScreenshotTest {
    @get:Rule
    val composeRule = createEmptyComposeRule()
    private lateinit var app: CollabApplication
    private var scenario: ActivityScenario<MainActivity>? = null
    private lateinit var viewModel: CollabViewModel
    private val prefix: String
        get() = InstrumentationRegistry.getArguments().getString("screenshotPrefix") ?: "shot"
    private fun resetIso(epochSeconds: Long): String = Instant.ofEpochSecond(epochSeconds).toString()
    private fun usageLimits(nowSec: Long, rollingPercent: Double, weeklyStatus: String) = ProviderUsage(
        listOf(
            ProviderUsageLimit("rolling", "ok", rollingPercent, resetIso(nowSec + 9_000L)),
            ProviderUsageLimit("weekly", weeklyStatus, 19.0, resetIso(nowSec + 302_400L)),
            ProviderUsageLimit("monthly", "ok", 3.0, resetIso(nowSec + 1_296_000L)),
        ),
    )
    @Before
    fun setUp() {
        app = CollabTestSupport.app()
        CollabTestSupport.grantPermissions()
        shell("input keyevent KEYCODE_WAKEUP")
        shell("wm dismiss-keyguard")
    }
    @After
    fun tearDown() {
        runCatching { scenario?.close() }
        scenario = null
        runCatching { app.container.clock = System::currentTimeMillis }
        runCatching { CollabTestSupport.setNightMode("no") }
        runCatching { shell("wm size reset") }
        runCatching {
            shell("cmd locale set-app-locales ${CollabTestSupport.PACKAGE_NAME} --locales en-US")
        }
        runCatching { runBlocking { app.container.closeForTests() } }
    }
    @Test
    fun captureContextUsageWithUsageAndQuotaZh() {
        prepareZhLight()
        val nowSec = System.currentTimeMillis() / 1000
        val kimi = FakeUiKimiGateway().apply {
            providerUsageResponder = { _, _ -> usageLimits(nowSec, 80.0, "rate-limited") }
            enqueue(
                ModelCompletion(
                    content = "Measured answer",
                    reasoning = null,
                    toolCalls = emptyList(),
                    usage = TokenUsage(promptTokens = 262_144, completionTokens = 8, totalTokens = 262_152),
                    finishReason = "stop",
                ),
            )
        }
        launchChat(
            kimi = kimi,
            headerQuota = ProviderQuota(
                listOf(
                    ProviderQuotaWindow("requests", false, limit = 1000, remaining = 900, resetAtEpochSeconds = nowSec + 2_700L),
                    ProviderQuotaWindow("tokens", false, limit = 1_000_000, remaining = 250_000),
                    ProviderQuotaWindow("5h", true, percent = 55.0, resetAtEpochSeconds = nowSec + 7_200L),
                ),
            ),
            nowMillis = nowSec * 1000L,
        )
        composeRule.onNodeWithTag("composer_input").performTextInput("Measure context usage")
        composeRule.onNodeWithTag("composer_action_button").performClick()
        CollabTestSupport.waitFor("usage recorded") {
            viewModel.uiState.value.lastPromptTokens == 262_144L
        }
        composeRule.waitForIdle()
        composeRule.onNodeWithTag("composer_action_button").performTouchInput { longClick() }
        waitForTag("context_detail_panel")
        waitForTag("context_detail_quota_rolling")
        CollabTestSupport.waitFor("usage limits loaded") {
            viewModel.uiState.value.providerUsage[ProviderCatalog.KIMI_CODE] is ProviderUsageState.Ready
        }
        composeRule.waitForIdle()
        composeRule.onNodeWithTag("context_detail_model")
            .assertTextEquals("Kimi Code · Kimi K3.2 Flash")
        composeRule.onNodeWithTag("context_detail_effort").assertTextEquals("高")
        composeRule.onNodeWithTag("context_detail_percent").assertTextEquals("50%")
        composeRule.onNodeWithTag("context_detail_usage_caption").assertTextEquals("上下文已用 262k / 阈值 524k")
        composeRule.onNodeWithTag("context_detail_usage_bar").assert(
            SemanticsMatcher.expectValue(
                SemanticsProperties.ProgressBarRangeInfo,
                ProgressBarRangeInfo(0.5f, 0f..1f),
            ),
        )
        assertTrue("usage state hides empty hint", noTag("context_detail_empty"))
        assertTrue("quota eyebrow row is removed", noTag("context_detail_limits"))
        composeRule.onNodeWithText("5 小时窗口").assertIsDisplayed()
        composeRule.onNodeWithText("每周").assertIsDisplayed()
        composeRule.onNodeWithText("每月").assertIsDisplayed()
        composeRule.onNodeWithText("请求数").assertIsDisplayed()
        composeRule.onNodeWithText("Token").assertIsDisplayed()
        composeRule.onNodeWithTag("context_detail_quota_rolling").assertTextContains("80%", substring = true)
        composeRule.onNodeWithTag("context_detail_quota_reset_rolling").assertTextContains("· 2h30m", substring = true)
        assertTrue("reset wording is gone", composeRule.onAllNodesWithText("重置", substring = true).fetchSemanticsNodes().isEmpty())
        for (id in listOf("rolling", "weekly", "monthly")) {
            composeRule.onNodeWithTag("context_detail_quota_expected_$id")
                .assertTextContains("预期 50%", substring = true)
            composeRule.onNodeWithTag("context_detail_quota_expected_tick_$id").assertIsDisplayed()
        }
        composeRule.onNodeWithTag("context_detail_quota_burnout_rolling")
            .assertTextContains("按当前速度约 37m 后用完", substring = true)
        assertTrue("weekly shows no burn-out warning", noTag("context_detail_quota_burnout_weekly"))
        assertTrue("monthly shows no burn-out warning", noTag("context_detail_quota_burnout_monthly"))
        composeRule.onNodeWithTag("context_detail_quota_weekly").assertTextContains("19%", substring = true)
        composeRule.onNodeWithTag("context_detail_quota_reset_weekly").assertTextContains("· 3d12h", substring = true)
        composeRule.onNodeWithTag("context_detail_quota_limited_weekly").assertIsDisplayed()
        composeRule.onNodeWithTag("context_detail_quota_monthly").assertTextContains("3%", substring = true)
        composeRule.onNodeWithTag("context_detail_quota_reset_monthly").assertTextContains("· 15d", substring = true)
        assertTrue("usage endpoint window supersedes header 5h", noTag("context_detail_quota_5h"))
        composeRule.onNodeWithTag("context_detail_quota_requests").assertTextContains("900 / 1000", substring = true)
        composeRule.onNodeWithTag("context_detail_quota_reset_requests").assertTextContains("· 45m", substring = true)
        composeRule.onNodeWithTag("context_detail_quota_tokens").assertTextContains("250k / 1M", substring = true)
        assertTrue("rows without reset timestamp show no suffix", noTag("context_detail_quota_reset_tokens"))
        recordBanner(
            "usage-quota dialog=${bounds("context_detail_dialog")} " +
                "model=${bounds("context_detail_model")} " +
                "effort=${bounds("context_detail_effort")} " +
                "percent=${bounds("context_detail_percent")} " +
                "caption=${bounds("context_detail_usage_caption")} " +
                "bar=${bounds("context_detail_usage_bar")} " +
                "fill=${bounds("context_detail_usage_fill")} " +
                "rolling=${bounds("context_detail_quota_rolling")} " +
                "reset-rolling=${bounds("context_detail_quota_reset_rolling")} " +
                "weekly=${bounds("context_detail_quota_weekly")} " +
                "reset-weekly=${bounds("context_detail_quota_reset_weekly")} " +
                "limited-weekly=${bounds("context_detail_quota_limited_weekly")} " +
                "monthly=${bounds("context_detail_quota_monthly")} " +
                "reset-monthly=${bounds("context_detail_quota_reset_monthly")} " +
                "requests=${bounds("context_detail_quota_requests")} " +
                "reset-requests=${bounds("context_detail_quota_reset_requests")} " +
                "tokens=${bounds("context_detail_quota_tokens")}",
        )
        capture("context-usage-usage-quota-zh.png")
        recordBanner("screenshots-dir=${screenshotsDir().absolutePath}")
        assertSheetGeometry("usage-quota")
        assertHeroBarMatchesPercent("usage-quota", 50)
        assertPillSingleLine()
        assertQuotaValuesRightAligned("usage-quota")
        assertQuotaRowsSingleLine("usage-quota")
        assertQuotaSpacing("usage-quota")
    }
    @Test
    fun captureContextUsageEmptyNoQuotaZh() {
        prepareZhLight()
        val kimi = FakeUiKimiGateway().apply {
            providerUsageResponder = { _, _ -> ProviderUsage(emptyList()) }
        }
        launchChat(kimi = kimi)
        composeRule.onNodeWithTag("composer_action_button").performTouchInput { longClick() }
        waitForTag("context_detail_panel")
        CollabTestSupport.waitFor("usage limits loaded") {
            viewModel.uiState.value.providerUsage[ProviderCatalog.KIMI_CODE] is ProviderUsageState.Ready
        }
        waitForTag("context_detail_empty")
        composeRule.waitForIdle()
        composeRule.onNodeWithTag("context_detail_model")
            .assertTextEquals("Kimi Code · Kimi K3.2 Flash")
        composeRule.onNodeWithTag("context_detail_effort").assertTextEquals("高")
        composeRule.onNodeWithText("发送一条消息后显示用量").assertIsDisplayed()
        assertTrue("no quota block without quota data", noTag("context_detail_limits"))
        assertTrue("no quota empty line", noTag("context_detail_limits_empty"))
        composeRule.onNodeWithTag("context_detail_usage_caption").assertTextEquals("发送一条消息后显示用量")
        composeRule.onNodeWithTag("context_detail_percent").assertTextEquals("—")
        composeRule.onNodeWithTag("context_detail_usage_bar").assert(
            SemanticsMatcher.expectValue(
                SemanticsProperties.ProgressBarRangeInfo,
                ProgressBarRangeInfo(0f, 0f..1f),
            ),
        )
        recordBanner(
            "empty-no-quota dialog=${bounds("context_detail_dialog")} " +
                "model=${bounds("context_detail_model")} " +
                "effort=${bounds("context_detail_effort")} " +
                "percent=${bounds("context_detail_percent")} " +
                "empty=${bounds("context_detail_empty")} " +
                "bar=${bounds("context_detail_usage_bar")}",
        )
        capture("context-usage-empty-noquota-zh.png")
        recordBanner("screenshots-dir=${screenshotsDir().absolutePath}")
        assertSheetGeometry("empty-no-quota")
        assertPillSingleLine()
    }
    @Test
    fun captureContextUsageEmptyWithQuotaZh() {
        prepareZhLight()
        val nowSec = System.currentTimeMillis() / 1000
        val kimi = FakeUiKimiGateway().apply {
            providerUsageResponder = { _, _ -> usageLimits(nowSec, 26.0, "ok") }
        }
        launchChat(kimi = kimi, nowMillis = nowSec * 1000L)
        composeRule.onNodeWithTag("composer_action_button").performTouchInput { longClick() }
        waitForTag("context_detail_panel")
        waitForTag("context_detail_quota_rolling")
        CollabTestSupport.waitFor("usage limits loaded") {
            viewModel.uiState.value.providerUsage[ProviderCatalog.KIMI_CODE] is ProviderUsageState.Ready
        }
        composeRule.waitForIdle()
        composeRule.onNodeWithTag("context_detail_empty").assertIsDisplayed()
        composeRule.onNodeWithText("发送一条消息后显示用量").assertIsDisplayed()
        composeRule.onNodeWithTag("context_detail_usage_caption").assertTextEquals("发送一条消息后显示用量")
        composeRule.onNodeWithTag("context_detail_percent").assertTextEquals("—")
        assertTrue("quota eyebrow row is removed", noTag("context_detail_limits"))
        composeRule.onNodeWithTag("context_detail_quota_rolling").assertTextContains("26%", substring = true)
        composeRule.onNodeWithTag("context_detail_quota_weekly").assertTextContains("19%", substring = true)
        composeRule.onNodeWithTag("context_detail_quota_monthly").assertTextContains("3%", substring = true)
        for (id in listOf("rolling", "weekly", "monthly")) {
            composeRule.onNodeWithTag("context_detail_quota_expected_$id")
                .assertTextContains("预期 50%", substring = true)
            composeRule.onNodeWithTag("context_detail_quota_expected_tick_$id").assertIsDisplayed()
            assertTrue("$id shows no burn-out warning", noTag("context_detail_quota_burnout_$id"))
        }
        assertTrue("usage endpoint window supersedes header 5h", noTag("context_detail_quota_5h"))
        recordBanner(
            "empty-quota dialog=${bounds("context_detail_dialog")} " +
                "model=${bounds("context_detail_model")} " +
                "effort=${bounds("context_detail_effort")} " +
                "percent=${bounds("context_detail_percent")} " +
                "empty=${bounds("context_detail_empty")} " +
                "bar=${bounds("context_detail_usage_bar")} " +
                "rolling=${bounds("context_detail_quota_rolling")} " +
                "reset-rolling=${bounds("context_detail_quota_reset_rolling")} " +
                "weekly=${bounds("context_detail_quota_weekly")} " +
                "reset-weekly=${bounds("context_detail_quota_reset_weekly")} " +
                "monthly=${bounds("context_detail_quota_monthly")} " +
                "reset-monthly=${bounds("context_detail_quota_reset_monthly")}",
        )
        capture("context-usage-empty-quota-zh.png")
        recordBanner("screenshots-dir=${screenshotsDir().absolutePath}")
        assertSheetGeometry("empty-quota")
        assertPillSingleLine()
        assertQuotaValuesRightAligned("empty-quota")
        assertQuotaRowsSingleLine("empty-quota")
        assertQuotaSpacing("empty-quota")
    }
    private fun prepareZhLight() {
        assumeTrue(
            "Per-app locale switching requires Android 13+",
            Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU,
        )
        CollabTestSupport.setNightMode("no")
        shell("wm size reset")
        setLocale("zh-CN")
    }
    private fun launchChat(
        kimi: FakeUiKimiGateway,
        headerQuota: ProviderQuota? = null,
        nowMillis: Long = System.currentTimeMillis(),
    ) {
        assertTrue(runBlocking { app.container.resetForTests(FakeUiNodeGateway(), kimi) })
        runBlocking {
            app.container.stores!!.settings.saveApiKey("test-director-key")
            app.container.stores!!.settings.saveAgentSettings(
                AgentSettings(
                    providerId = ProviderCatalog.KIMI_CODE,
                    modelId = ProviderCatalog.KIMI_FLASH_MODEL,
                    effort = "high",
                    contextThresholdPercent = 50,
                ),
            )
            headerQuota?.let {
                app.container.providerQuotaStore.update(ProviderCatalog.KIMI_CODE, it)
            }
        }
        val launched = ActivityScenario.launch(MainActivity::class.java)
        scenario = launched
        app.container.clock = { nowMillis }
        launched.onActivity { activity ->
            activity.window.clearFlags(WindowManager.LayoutParams.FLAG_SECURE)
            viewModel = ViewModelProvider(activity)[CollabViewModel::class.java]
        }
        CollabTestSupport.waitFor("chat loaded") { !viewModel.uiState.value.loading }
        CollabTestSupport.waitFor("configured model applied") {
            val settings = viewModel.uiState.value.agentSettings
            settings.providerId == ProviderCatalog.KIMI_CODE &&
                settings.modelId == ProviderCatalog.KIMI_FLASH_MODEL &&
                settings.effort == "high"
        }
        composeRule.waitForIdle()
    }
    private fun assertSheetGeometry(label: String) {
        val dialog = bounds("context_detail_dialog")
        val screen = bounds("context_detail_panel")
        val tags = listOf(
            "context_detail_header",
            "context_detail_model",
            "context_detail_effort",
            "context_detail_usage",
            "context_detail_usage_bar",
        )
        for (tag in tags) {
            if (noTag(tag)) continue
            val node = bounds(tag)
            assertTrue(
                "$label $tag inside sheet: node=$node dialog=$dialog",
                node.left >= dialog.left - 1f && node.right <= dialog.right + 1f &&
                    node.top >= dialog.top - 1f && node.bottom <= dialog.bottom + 1f,
            )
        }
        assertTrue(
            "$label sheet stays inside the screen: dialog=$dialog panel=$screen",
            dialog.top >= screen.top - 1f && dialog.bottom <= screen.bottom + 1f &&
                dialog.left >= screen.left - 1f && dialog.right <= screen.right + 1f,
        )
    }
    private fun assertHeroBarMatchesPercent(label: String, percent: Int) {
        val track = bounds("context_detail_usage_bar")
        val fill = bounds("context_detail_usage_fill")
        assertEquals(
            "$label hero bar fill width matches $percent%",
            percent / 100f,
            fill.width / track.width,
            0.02f,
        )
        assertTrue("$label hero bar aligned to dialog padding", fill.left >= track.left - 1f)
    }
    private fun assertPillSingleLine() {
        val header = bounds("context_detail_header")
        val model = bounds("context_detail_model")
        val effort = bounds("context_detail_effort")
        assertTrue("effort pill stays on the header line", abs(effort.center.y - model.center.y) < 10f)
        assertTrue("effort pill stays within header height", effort.top >= header.top - 1f && effort.bottom <= header.bottom + 1f)
        assertTrue("model truncates before the pill", model.right <= effort.left + 1f)
    }
    private fun assertQuotaValuesRightAligned(label: String) {
        val density = InstrumentationRegistry.getInstrumentation()
            .targetContext.resources.displayMetrics.density
        val dialog = bounds("context_detail_dialog")
        val left = dialog.left + 16f * density
        val right = dialog.right - 16f * density
        val ids = listOf("rolling", "weekly", "monthly", "requests", "tokens", "5h", "7d")
        val percents = setOf("rolling", "weekly", "monthly", "5h", "7d")
        val valueEdges = ArrayList<Float>()
        val labelEdges = ArrayList<Float>()
        val barWidths = ArrayList<Float>()
        for (id in ids) {
            val valueTag = "context_detail_quota_$id"
            if (noTag(valueTag)) continue
            val labelBounds = bounds("context_detail_quota_label_$id")
            labelEdges += labelBounds.left
            assertEquals("$label $id label left edge", left, labelBounds.left, 1.5f)
            val rightEdge = if (!noTag("context_detail_quota_reset_$id")) {
                bounds("context_detail_quota_reset_$id").right
            } else {
                bounds(valueTag).right
            }
            valueEdges += rightEdge
            assertEquals("$label $id value right edge", right, rightEdge, 1.5f)
            val barTag = "context_detail_quota_bar_$id"
            if (id in percents) {
                val bar = bounds(barTag)
                barWidths += bar.width
                assertEquals("$label $id bar width == content width", right - left, bar.width, 1.5f)
                assertEquals("$label $id bar left", left, bar.left, 1.5f)
                assertEquals("$label $id bar right", right, bar.right, 1.5f)
            } else {
                assertTrue("$label $id has no percent so its bar is hidden", noTag(barTag))
            }
        }
        assertTrue("$label has quota rows", valueEdges.size >= 2)
        for (edge in valueEdges.drop(1)) {
            assertEquals("$label quota value column shares right edge", valueEdges.first(), edge, 1f)
        }
        for (edge in labelEdges.drop(1)) {
            assertEquals("$label quota label column shares left edge", labelEdges.first(), edge, 1f)
        }
        recordBanner(
            "$label quota-geometry contentWidth=${right - left} " +
                "labelLefts=$labelEdges valueRights=$valueEdges barWidths=$barWidths",
        )
    }
    private fun assertQuotaSpacing(label: String) {
        val usage = bounds("context_detail_usage")
        val firstRow = bounds("context_detail_quota_rolling")
        val density = InstrumentationRegistry.getInstrumentation()
            .targetContext.resources.displayMetrics.density
        val gapDp = (firstRow.top - usage.bottom) / density
        assertTrue(
            "$label quota rows follow the usage block with 18dp spacing: $gapDp dp",
            gapDp in 16f..20f,
        )
    }
    private fun assertQuotaRowsSingleLine(label: String) {
        val ids = listOf("rolling", "weekly", "monthly", "requests", "tokens", "5h", "7d")
        for (id in ids) {
            val valueTag = "context_detail_quota_$id"
            val resetTag = "context_detail_quota_reset_$id"
            if (noTag(valueTag)) continue
            val value = bounds(valueTag)
            if (!noTag(resetTag)) {
                val reset = bounds(resetTag)
                assertTrue(
                    "$label $id value and reset share one line: value=$value reset=$reset",
                    abs(value.center.y - reset.center.y) <= 4f,
                )
            }
            assertTrue(
                "$label $id value stays on a single line: $value",
                value.height <= 64f,
            )
        }
    }
    private fun noTag(tag: String): Boolean =
        composeRule.onAllNodesWithTag(tag).fetchSemanticsNodes().isEmpty()
    private fun bounds(tag: String) =
        composeRule.onNodeWithTag(tag).fetchSemanticsNode().boundsInRoot
    private fun waitForTag(tag: String) {
        composeRule.waitUntil(10_000) {
            composeRule.onAllNodesWithTag(tag).fetchSemanticsNodes().isNotEmpty()
        }
        composeRule.waitForIdle()
    }
    private fun recordBanner(text: String) {
        composeRule.waitForIdle()
        val dir = screenshotsDir()
        dir.mkdirs()
        File(dir, "${prefix}_context-usage-layout.txt").appendText(text + "\n")
    }
    private fun capture(name: String) {
        composeRule.waitForIdle()
        SystemClock.sleep(350)
        InstrumentationRegistry.getInstrumentation().waitForIdleSync()
        val bitmap = InstrumentationRegistry.getInstrumentation().uiAutomation.takeScreenshot()
        val dir = screenshotsDir()
        dir.mkdirs()
        FileOutputStream(File(dir, "${prefix}_$name")).use { out ->
            bitmap.compress(Bitmap.CompressFormat.PNG, 100, out)
        }
    }
    private fun screenshotsDir(): File {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        return context.getExternalMediaDirs().firstOrNull()
            ?.let { File(it, "files/screenshots") }
            ?: File("/sdcard/Android/media/${context.packageName}/files/screenshots")
    }
    private fun setLocale(tag: String) {
        val locale = if (tag == "zh-CN") "zh-CN" else "en-US"
        shell("cmd locale set-app-locales ${CollabTestSupport.PACKAGE_NAME} --locales $locale")
        CollabTestSupport.waitFor("app locale $locale") {
            shell("cmd locale get-app-locales ${CollabTestSupport.PACKAGE_NAME}").contains(locale)
        }
        SystemClock.sleep(500)
    }
    private fun shell(command: String): String = CollabTestSupport.shell(command)
}
