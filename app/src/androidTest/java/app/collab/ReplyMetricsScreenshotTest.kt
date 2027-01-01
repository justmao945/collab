package app.collab

import android.graphics.Bitmap
import android.os.SystemClock
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.junit4.createEmptyComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithTag
import androidx.lifecycle.ViewModelProvider
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import app.collab.data.ChatStore
import app.collab.db.TimelineMessageEntity
import java.io.File
import java.io.FileOutputStream
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/** Renders a settled assistant reply with its duration/cache/cost footer in zh/en and light/dark. */
@RunWith(AndroidJUnit4::class)
class ReplyMetricsScreenshotTest {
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
        runCatching {
            CollabTestSupport.shell(
                "cmd locale set-app-locales ${CollabTestSupport.PACKAGE_NAME} --locales en-US",
            )
        }
        runCatching { runBlocking { app.container.closeForTests() } }
        SystemClock.sleep(300)
    }

    @Test
    fun zhDarkShowsReplyMetricsFooter() {
        runCase(
            locale = "zh-CN",
            nightMode = "yes",
            screenshotName = "reply_metrics_zh_dark",
            expectedTexts = listOf("3.4 秒", "缓存 72%", "花费 ¥0.012"),
        )
    }

    @Test
    fun zhLightShowsReplyMetricsFooter() {
        runCase(
            locale = "zh-CN",
            nightMode = "no",
            screenshotName = "reply_metrics_zh_light",
            expectedTexts = listOf("3.4 秒", "缓存 72%", "花费 ¥0.012"),
        )
    }

    @Test
    fun enDarkShowsReplyMetricsFooter() {
        runCase(
            locale = "en-US",
            nightMode = "yes",
            screenshotName = "reply_metrics_en_dark",
            expectedTexts = listOf("3.4 s", "cache 72%", "cost ¥0.012"),
        )
    }

    private fun runCase(
        locale: String,
        nightMode: String,
        screenshotName: String,
        expectedTexts: List<String>,
    ) {
        closeScenario()
        setLocale(locale)
        CollabTestSupport.setNightMode(nightMode)
        assertTrue(runBlocking { app.container.resetForTests(FakeUiNodeGateway(), FakeUiKimiGateway()) })
        seedTimeline()
        launch()

        waitForTag("assistant_reply_metrics")
        composeRule.waitForIdle()
        assertFooterTexts(expectedTexts)
        SystemClock.sleep(450)
        composeRule.waitForIdle()
        capture(screenshotName)
    }

    private fun seedTimeline() {
        val now = System.currentTimeMillis()
        runBlocking {
            val dao = app.container.stores!!.database.timelineDao()
            dao.upsert(
                TimelineMessageEntity(
                    id = "reply-metrics-user",
                    role = ChatStore.ROLE_USER,
                    content = "数据库迁移和回复指标都完成了吗？",
                    createdAt = now - 60_000L,
                    status = ChatStore.STATUS_COMPLETE,
                    kind = ChatStore.KIND_CHAT,
                ),
            )
            dao.upsert(
                TimelineMessageEntity(
                    id = "reply-metrics-assistant",
                    role = ChatStore.ROLE_ASSISTANT,
                    content = "已完成修复并通过全部测试。\n\n主要改动包括数据库迁移与回复底部指标展示。",
                    createdAt = now,
                    status = ChatStore.STATUS_COMPLETE,
                    kind = ChatStore.KIND_CHAT,
                    replyMetrics =
                        """{"durationMs":3400,"promptTokens":17200,"cachedTokens":12400,""" +
                            """"completionTokens":610,"costs":{"CNY":0.01234}}""",
                ),
            )
        }
    }

    private fun assertFooterTexts(expectedTexts: List<String>) {
        val footer = composeRule.onNodeWithTag("assistant_reply_metrics", useUnmergedTree = true)
        footer.assertExists()
        val texts = footer.fetchSemanticsNode().children.flatMap { child ->
            child.config.getOrNull(SemanticsProperties.Text).orEmpty().map { it.text }
        }
        val joined = texts.joinToString(" | ")
        for (expected in expectedTexts) {
            assertTrue("Expected '$expected' in footer texts but found: $joined", joined.contains(expected))
        }
    }

    private fun setLocale(locale: String) {
        CollabTestSupport.shell(
            "cmd locale set-app-locales ${CollabTestSupport.PACKAGE_NAME} --locales $locale",
        )
        CollabTestSupport.waitFor("app locale $locale") {
            CollabTestSupport.shell(
                "cmd locale get-app-locales ${CollabTestSupport.PACKAGE_NAME}",
            ).contains(locale)
        }
        SystemClock.sleep(500)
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

    private fun waitForTag(tag: String) {
        composeRule.waitUntil(10_000) {
            composeRule.onAllNodesWithTag(tag, useUnmergedTree = true)
                .fetchSemanticsNodes().isNotEmpty()
        }
        composeRule.waitForIdle()
    }

    private fun capture(name: String) {
        composeRule.waitForIdle()
        SystemClock.sleep(350)
        InstrumentationRegistry.getInstrumentation().waitForIdleSync()
        val bitmap = InstrumentationRegistry.getInstrumentation().uiAutomation.takeScreenshot()
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val dir = File(context.getExternalFilesDir(null) ?: context.filesDir, "screenshots-reply-metrics")
        dir.mkdirs()
        FileOutputStream(File(dir, "$name.png")).use { out ->
            bitmap.compress(Bitmap.CompressFormat.PNG, 100, out)
        }
        CollabTestSupport.shell("mkdir -p /sdcard/Pictures/collab-screenshots-reply-metrics")
        CollabTestSupport.shell("screencap -p /sdcard/Pictures/collab-screenshots-reply-metrics/$name.png")
    }
}
