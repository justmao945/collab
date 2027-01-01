package app.collab

import android.graphics.Bitmap
import android.graphics.Path
import android.graphics.RectF
import android.graphics.Typeface
import android.os.Build
import android.os.SystemClock
import android.text.Spanned
import android.text.TextPaint
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.widget.TextView
import androidx.compose.ui.test.junit4.createEmptyComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.lifecycle.ViewModelProvider
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import app.collab.db.TimelineMessageEntity
import app.collab.ui.MARKDOWN_MEDIUM_FAMILY
import app.collab.ui.MarkdownInlineCodeTextSpan
import app.collab.ui.MarkdownTableSpan
import app.collab.ui.MarkdownTextView
import java.io.File
import java.io.FileOutputStream
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/**
 * Captures a Director answer with a 6-column table and a 2-column table on the phone's zh-CN
 * locale and large font scale. The wide table must render as stacked row blocks; the narrow one
 * must keep the grid. A second capture checks inline code typography in a real CJK paragraph.
 */
@RunWith(AndroidJUnit4::class)
class ChatTableScreenshotTest {
    @get:Rule
    val composeRule = createEmptyComposeRule()

    private lateinit var app: CollabApplication
    private var scenario: ActivityScenario<MainActivity>? = null
    private val prefix: String
        get() = InstrumentationRegistry.getArguments().getString("screenshotPrefix") ?: "shot"

    private val markdown = """
        | Tier | Profile ID | 名称 | 执行器 | 模型 | 推理强度 |
        | --- | --- | --- | --- | --- | --- |
        | small | omp-small-dev | 快速任务 | omp | DeepSeek V4.1 Flash 1214 | low |
        | good | omp-good-dev | 日常实现 | omp | Kimi K3.2 Flash Preview 2026-01-15 | high |
        | slow | omp-slow-dev | 深度分析 | omp | Kimi K3.2 Flash Preview 2026-01-15 | max |

        | 参数 | 说明 |
        | --- | --- |
        | listen | 监听地址 |
        | dataDir | 数据目录 |
    """.trimIndent()

    private val inlineCodeParagraph =
        "当前唯一项目 `craft` 的活跃子代理数为 0，位于节点 `just-lecoo-minipro`："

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
            CollabTestSupport.shell("cmd locale set-app-locales ${CollabTestSupport.PACKAGE_NAME} --locales en-US")
        }
        runCatching { CollabTestSupport.setNightMode("no") }
        runCatching { runBlocking { app.container.closeForTests() } }
    }

    @Test
    fun sixColumnTableRendersStackedAtZhLargeFont() {
        assumeTrue(
            "Per-app locale switching requires Android 13+",
            Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU,
        )
        configureZhDark()
        seedTimeline(inlineCode = false)
        launchAndWaitFor("Tier")
        val view = requireNotNull(findMarkdownView("Tier"))
        val text = view.text
        val tables = (text as? Spanned)
            ?.getSpans(0, text.length, MarkdownTableSpan::class.java)
            .orEmpty()
        assertEquals("both tables must be rendered", 2, tables.size)
        val density = InstrumentationRegistry.getInstrumentation()
            .targetContext.resources.displayMetrics.density
        val fontScale = InstrumentationRegistry.getInstrumentation()
            .targetContext.resources.configuration.fontScale
        val stacked = requireNotNull(tables.firstOrNull { it.isStacked() }) {
            "6-column table must be stacked: modes=${tables.map { it.isStacked() to it.columnWidths().toList() }}"
        }
        val grid = requireNotNull(tables.firstOrNull { !it.isStacked() }) {
            "2-column table must keep the grid: modes=${tables.map { it.isStacked() to it.columnWidths().toList() }}"
        }
        assertEquals("3 body blocks", 3, stacked.stackedBlockCount())
        assertEquals("stacked table has no grid columns", 0, stacked.columnWidths().size)
        val stackPadding = (12f * density).toInt()
        for (block in 0 until stacked.stackedBlockCount()) {
            val blockLayout = requireNotNull(stacked.stackedBlockLayout(block))
            assertTrue(
                "stacked block $block must span the card's inner width",
                blockLayout.width == view.width - 2 * stackPadding &&
                    blockLayout.width >= 96f * density - 2 * stackPadding,
            )
        }
        assertEquals(2, grid.columnWidths().size)
        assertEquals("grid fills the content width", view.width, grid.columnWidths().sum())
        assertTrue(
            "2-column grid cells must be at least 96dp wide",
            grid.columnWidths().all { it >= 96f * density },
        )
        val banner = buildString {
            append("fontScale=$fontScale viewWidth=${view.width} viewHeight=${view.height} ")
            append("stacked[blocks=${stacked.stackedBlockCount()}")
            for (block in 0 until stacked.stackedBlockCount()) {
                val blockLayout = requireNotNull(stacked.stackedBlockLayout(block))
                append(" block$block=${blockLayout.width}x${stacked.stackedBlockHeight(block)}")
            }
            append("] grid[columns=${grid.columnWidths().toList()} rows=${grid.rowCount()}]\n")
        }
        val dir = screenshotDir().apply { mkdirs() }
        File(dir, "${prefix}_chat-table-layout.txt").appendText(banner)
        capture(File(dir, "${prefix}_zh-1.15-chat-stacked-table.png"))
    }

    @Test
    fun inlineCodeTypographyAtZhLargeFont() {
        assumeTrue(
            "Per-app locale switching requires Android 13+",
            Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU,
        )
        configureZhDark()
        seedTimeline(inlineCode = true)
        launchAndWaitFor("just-lecoo-minipro")
        val view = requireNotNull(findMarkdownView("just-lecoo-minipro"))
        val text = view.text as Spanned
        val layout = requireNotNull(view.layout)
        val density = InstrumentationRegistry.getInstrumentation()
            .targetContext.resources.displayMetrics.density
        val fontScale = InstrumentationRegistry.getInstrumentation()
            .targetContext.resources.configuration.fontScale
        val spans = text.getSpans(0, text.length, MarkdownInlineCodeTextSpan::class.java)
            .sortedBy { text.getSpanStart(it) }
        assertEquals("two inline code tokens must render", 2, spans.size)
        assertEquals("craft", spans[0].let { text.subSequence(text.getSpanStart(it), text.getSpanEnd(it)).toString() })
        assertEquals(
            "just-lecoo-minipro",
            spans[1].let { text.subSequence(text.getSpanStart(it), text.getSpanEnd(it)).toString() },
        )
        val banner = StringBuilder()
        banner.append("fontScale=$fontScale density=$density viewWidth=${view.width} ")
        banner.append("viewHeight=${view.height} lineCount=${layout.lineCount}\n")
        for (span in spans) {
            val start = text.getSpanStart(span)
            val end = text.getSpanEnd(span)
            assertFalse(
                "inline code must not rewrite spaces to NBSP",
                text.subSequence(start, end).any { it == '\u00A0' },
            )
            val paint = TextPaint(view.paint)
            span.updateMeasureState(paint)
            assertEquals(
                "inline code must use the medium body typeface",
                Typeface.create(MARKDOWN_MEDIUM_FAMILY, Typeface.NORMAL),
                paint.typeface,
            )
            assertFalse(
                "inline code must not be monospace",
                paint.typeface == Typeface.MONOSPACE,
            )
            assertEquals(
                "inline code must use codeInk",
                view.currentTextColor,
                paint.color,
            )
            assertEquals(
                "inline code must keep the body text size",
                view.paint.textSize,
                paint.textSize,
                0.01f,
            )
            for (index in start until end) {
                val charLine = layout.getLineForOffset(index)
                val x = layout.getPrimaryHorizontal(index)
                assertTrue(
                    "inline code char $index must lie on its line",
                    index >= layout.getLineStart(charLine) && index < layout.getLineEnd(charLine),
                )
                assertTrue(
                    "inline code char $index must stay on screen: x=$x width=${layout.width}",
                    x >= -0.5f && x <= layout.width + 0.5f,
                )
            }
            val path = Path()
            @Suppress("DEPRECATION")
            layout.getSelectionPath(start, end, path)
            val bounds = RectF().also { path.computeBounds(it, true) }
            val glyph = paint.measureText(text, start, end)
            assertTrue(
                "inline code must stay inside the view width: bounds=$bounds width=${layout.width}",
                bounds.left >= -0.5f && bounds.right <= layout.width + 0.5f,
            )
            assertTrue(
                "inline code must keep normal glyph advance without painted padding: " +
                    "bounds=${bounds.width()} glyph=$glyph",
                kotlin.math.abs(bounds.width() - glyph) <= 1.5f,
            )
            banner.append("token=${text.subSequence(start, end)} ")
            banner.append("line=${layout.getLineForOffset(start)}..${layout.getLineForOffset(end - 1)} ")
            banner.append("bounds=${bounds.width()} glyph=$glyph ")
            banner.append("typeface=${paint.typeface}\n")
        }
        val colon = text.indexOf('：')
        assertTrue("trailing colon must follow the token", colon >= text.getSpanEnd(spans[1]))
        assertTrue(
            "trailing ： must not start a line",
            layout.getLineStart(layout.getLineForOffset(colon)) != colon,
        )
        assertEquals(
            "trailing ： must stay with the token line",
            layout.getLineForOffset(text.getSpanEnd(spans[1]) - 1),
            layout.getLineForOffset(colon),
        )
        for (line in 0 until layout.lineCount) {
            banner.append("line$line=[${text.subSequence(layout.getLineStart(line), layout.getLineEnd(line))}]\n")
        }
        val dir = screenshotDir().apply { mkdirs() }
        File(dir, "${prefix}_chat-inline-code-layout.txt").appendText(banner.toString())
        capture(File(dir, "${prefix}_zh-1.15-chat-inline-code.png"))
    }

    private fun configureZhDark() {
        CollabTestSupport.shell("cmd locale set-app-locales ${CollabTestSupport.PACKAGE_NAME} --locales zh-CN")
        CollabTestSupport.setNightMode("yes")
        SystemClock.sleep(300)
        assertTrue(runBlocking { app.container.resetForTests(FakeUiNodeGateway(), FakeUiKimiGateway()) })
    }

    private fun seedTimeline(inlineCode: Boolean) {
        runBlocking {
            val dao = app.container.stores!!.database.timelineDao()
            dao.upsert(
                TimelineMessageEntity(
                    id = "u-chat-table",
                    role = "user",
                    content = if (inlineCode) "当前活跃子代理情况" else "按档位列出当前配置",
                    createdAt = 10,
                    status = "complete",
                ),
            )
            dao.upsert(
                TimelineMessageEntity(
                    id = "a-chat-table",
                    role = "assistant",
                    content = if (inlineCode) inlineCodeParagraph else markdown,
                    createdAt = 20,
                    status = "complete",
                ),
            )
        }
    }

    private fun launchAndWaitFor(marker: String) {
        val launched = ActivityScenario.launch(MainActivity::class.java)
        scenario = launched
        val viewModelRef = AtomicReference<CollabViewModel>()
        launched.onActivity { activity ->
            activity.window.clearFlags(WindowManager.LayoutParams.FLAG_SECURE)
            viewModelRef.set(ViewModelProvider(activity)[CollabViewModel::class.java])
        }
        val viewModel = requireNotNull(viewModelRef.get())
        CollabTestSupport.waitFor("ui loaded") { !viewModel.uiState.value.loading }
        composeRule.waitForIdle()
        composeRule.waitUntil(10_000) {
            composeRule.onAllNodesWithTag("markdown_text", useUnmergedTree = true)
                .fetchSemanticsNodes().isNotEmpty()
        }
        waitForMarkdownView(marker)
    }

    private fun capture(file: File) {
        composeRule.waitForIdle()
        SystemClock.sleep(350)
        InstrumentationRegistry.getInstrumentation().waitForIdleSync()
        val bitmap = InstrumentationRegistry.getInstrumentation().uiAutomation.takeScreenshot()
        FileOutputStream(file).use { out ->
            bitmap.compress(Bitmap.CompressFormat.PNG, 100, out)
        }
    }

    private var lastDescriptions: List<String?> = emptyList()

    private fun screenshotDir(): File {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        return File(context.getExternalFilesDir(null) ?: context.filesDir, "screenshots")
    }

    private fun waitForMarkdownView(marker: String) {
        CollabTestSupport.waitFor("markdown view laid out") {
            val found = findMarkdownView(marker)
            if (found == null && lastDescriptions.isNotEmpty()) {
                throw AssertionError("no markdown view; textviews=$lastDescriptions")
            }
            found != null && found.width > 0 && found.height > 0 && found.layout != null
        }
    }

    private fun findMarkdownView(marker: String): MarkdownTextView? {
        val activity = AtomicReference<MainActivity>()
        scenario?.onActivity { activity.set(it) }
        val views = mutableListOf<View>()
        collectViews(activity.get()?.window?.decorView, views)
        val descriptions = views.filterIsInstance<TextView>().map { it.contentDescription?.toString()?.take(40) }
        return views.filterIsInstance<MarkdownTextView>()
            .firstOrNull { it.contentDescription?.contains(marker) == true }
            ?: null.also { if (views.isNotEmpty()) lastDescriptions = descriptions }
    }

    private fun collectViews(view: View?, out: MutableList<View>) {
        if (view == null) return
        out.add(view)
        if (view is ViewGroup) {
            for (index in 0 until view.childCount) collectViews(view.getChildAt(index), out)
        }
    }
}
