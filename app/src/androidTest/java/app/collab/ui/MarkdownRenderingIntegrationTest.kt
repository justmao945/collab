package app.collab.ui

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color as AndroidColor
import android.graphics.Path
import android.graphics.RectF
import android.graphics.Typeface
import android.text.Spanned
import android.text.TextPaint
import android.util.TypedValue
import android.view.View
import android.view.ViewGroup
import androidx.activity.ComponentActivity
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material3.MaterialTheme
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import io.noties.markwon.core.spans.CodeBlockSpan as NativeCodeBlockSpan
import io.noties.markwon.core.spans.CodeSpan as NativeCodeSpan
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import kotlin.math.ceil
import kotlin.math.floor
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/**
 * Regression coverage for the rendered Markdown spans and pixels, not just span geometry math.
 * It guards against stock CorePlugin code spans/visitors sneaking back in (for example after R8
 * class merging reorders Markwon plugins), and checks that inline code keeps monospace accent
 * styling plus reserved transparent padding while code blocks keep only their 1dp rounded border.
 */
@RunWith(AndroidJUnit4::class)
class MarkdownRenderingIntegrationTest {
    private class Rendered(val view: MarkdownTextView, val bitmap: Bitmap, val style: MarkdownStyle)

    @get:Rule
    val composeRule = createAndroidComposeRule<ComponentActivity>()

    @Test
    fun themedTableHeaderMatchesBodyInkInLightTheme() = assertThemedMarkdown(dark = false)

    @Test
    fun themedTableHeaderMatchesBodyInkInDarkTheme() = assertThemedMarkdown(dark = true)

    private fun assertThemedMarkdown(dark: Boolean) {
        val backgroundRef = AtomicInteger()
        val inkRef = AtomicInteger()
        composeRule.setContent {
            CollabTheme(darkTheme = dark) {
                val scheme = MaterialTheme.colorScheme
                backgroundRef.set(scheme.background.toArgb())
                inkRef.set(scheme.onSurface.toArgb())
                Box(
                    modifier = Modifier
                        .fillMaxSize()
                        .background(scheme.background),
                ) {
                    MarkdownText(
                        markdown = themedMarkdown,
                        color = scheme.onSurface,
                        modifier = Modifier
                            .fillMaxWidth()
                            .testTag("themed_markdown"),
                    )
                }
            }
        }
        composeRule.waitForIdle()
        val viewRef = AtomicReference<MarkdownTextView?>()
        composeRule.waitUntil(5_000) {
            composeRule.runOnUiThread {
                viewRef.set(findMarkdownView(composeRule.activity, themedMarkdown))
            }
            viewRef.get()?.let { it.width > 0 && it.height > 0 && it.layout != null } == true
        }
        val view = requireNotNull(viewRef.get())
        val bg = backgroundRef.get()
        val expectedInk = inkRef.get()
        val text = view.text as Spanned
        val table = text.getSpans(0, text.length, MarkdownTableSpan::class.java).single()
        val layout = requireNotNull(view.layout)
        val bitmap = Bitmap.createBitmap(view.width, view.height, Bitmap.Config.ARGB_8888)
        composeRule.runOnUiThread {
            val canvas = Canvas(bitmap)
            canvas.drawColor(bg)
            view.draw(canvas)
        }

        val tableTop = layout.getLineTop(layout.getLineForOffset(text.getSpanStart(table)))
        val headerInk = scanTableRowInk(bitmap, table, tableTop, row = 0, column = 1, bg = bg)
        val bodyInk = scanTableRowInk(bitmap, table, tableTop, row = 1, column = 1, bg = bg)
        assertEquals("header cell paint must be theme ink", expectedInk, table.cellLayout(0, 1)?.paint?.color)
        assertEquals("body cell paint must be theme ink", expectedInk, table.cellLayout(1, 1)?.paint?.color)
        assertEquals("header glyph color must equal body glyph color", bodyInk, headerInk)
        assertEquals("header glyph color must match theme ink", expectedInk, headerInk)
        assertEquals("body glyph color must match theme ink", expectedInk, bodyInk)
        assertTrue("header contrast must be >= 4.5: ${contrast(headerInk, bg)}", contrast(headerInk, bg) >= 4.5)
        assertTrue("body contrast must be >= 4.5: ${contrast(bodyInk, bg)}", contrast(bodyInk, bg) >= 4.5)

        val hairline = bitmap.getPixel(view.width / 4, tableTop + table.rowTop(1))
        assertTrue("table hairline contrast must be >= 3: ${contrast(hairline, bg)}", contrast(hairline, bg) >= 3.0)
        var outerBorder = bg
        val midY = tableTop + table.cardHeight() / 2
        for (x in 0..4) {
            val pixel = bitmap.getPixel(x, midY)
            if (contrast(pixel, bg) > contrast(outerBorder, bg)) outerBorder = pixel
        }
        assertTrue("table border contrast must be >= 3: ${contrast(outerBorder, bg)}", contrast(outerBorder, bg) >= 3.0)

        for (line in 0 until layout.lineCount) {
            val lineTop = layout.getLineTop(line)
            val lineBottom = layout.getLineBottom(line)
            if (lineBottom <= lineTop) continue
            val lineText = layout.text.subSequence(layout.getLineStart(line), layout.getLineEnd(line)).toString()
            val trimmed = lineText.trim()
            if (trimmed.startsWith("列表项") || trimmed.startsWith("引用内容")) {
                val textStart = layout.getPrimaryHorizontal(layout.getLineStart(line)).toInt().coerceAtLeast(1)
                val markerInk = scanInk(bitmap, 0, textStart, lineTop, lineBottom, bg)
                assertTrue(
                    "list/quote marker contrast must be >= 3: ${contrast(markerInk, bg)}",
                    contrast(markerInk, bg) >= 3.0,
                )
            }
            if (trimmed.contains("val x = 1")) {
                val borderInk = scanInk(bitmap, view.width - 4, view.width, lineTop, lineBottom, bg)
                assertTrue(
                    "code block border contrast must be >= 3: ${contrast(borderInk, bg)}",
                    contrast(borderInk, bg) >= 3.0,
                )
            }
            if (lineText.any { it == '\u00A0' } && trimmed.length <= 1) {
                val ruleInk = scanInk(bitmap, 0, view.width, lineTop, lineBottom, bg)
                assertTrue(
                    "thematic break contrast must be >= 3: ${contrast(ruleInk, bg)}",
                    contrast(ruleInk, bg) >= 3.0,
                )
            }
        }
    }

    private fun scanTableRowInk(
        bitmap: Bitmap,
        table: MarkdownTableSpan,
        tableTop: Int,
        row: Int,
        column: Int,
        bg: Int,
    ): Int {
        val top = tableTop + table.rowTop(row) + 6
        val bottom = tableTop + table.rowTop(row) + table.rowHeight(row) - 6
        val left = table.columnLeft(column) + 8
        return scanInk(bitmap, left, bitmap.width - 8, top, bottom, bg)
    }

    private fun scanInk(bitmap: Bitmap, left: Int, right: Int, top: Int, bottom: Int, bg: Int): Int {
        val bgLum = relativeLuminance(bg)
        var best = bg
        var bestDelta = -1.0
        for (y in top.coerceAtLeast(0) until bottom.coerceAtMost(bitmap.height)) {
            for (x in left.coerceAtLeast(0) until right.coerceAtMost(bitmap.width)) {
                val pixel = bitmap.getPixel(x, y)
                val delta = kotlin.math.abs(relativeLuminance(pixel) - bgLum)
                if (delta > bestDelta) {
                    bestDelta = delta
                    best = pixel
                }
            }
        }
        return best
    }

    private fun contrast(foreground: Int, background: Int): Double {
        val l1 = relativeLuminance(foreground)
        val l2 = relativeLuminance(background)
        return (maxOf(l1, l2) + 0.05) / (minOf(l1, l2) + 0.05)
    }

    private fun relativeLuminance(color: Int): Double {
        fun channel(value: Int): Double {
            val c = value / 255.0
            return if (c <= 0.04045) c / 12.92 else Math.pow((c + 0.055) / 1.055, 2.4)
        }
        return 0.2126 * channel((color shr 16) and 0xFF) +
            0.7152 * channel((color shr 8) and 0xFF) +
            0.0722 * channel(color and 0xFF)
    }

    private fun findMarkdownView(activity: ComponentActivity, markdown: String): MarkdownTextView? {
        val views = mutableListOf<View>()
        fun collect(view: View) {
            views += view
            if (view is ViewGroup) {
                for (index in 0 until view.childCount) collect(view.getChildAt(index))
            }
        }
        collect(activity.window.decorView)
        return views.filterIsInstance<MarkdownTextView>()
            .firstOrNull { it.contentDescription?.toString() == markdown }
    }

    private companion object {
        val themedMarkdown = "| 参数 | 说明 |\n| --- | --- |\n| alpha | 第一行正文 |\n" +
            "| beta | 第二行正文 |\n\n- 列表项\n\n> 引用内容\n\n" +
            "```kotlin\nval x = 1\n```\n\n---"
    }

    @Test
    fun inlineCodeReplacesCoreSpansWithMonospaceAccentAndReservedPadding() {
        for (fontSize in listOf(13f, 18f)) {
            val rendered = render("see `projectId` here\n\nand `collab` now", fontSize)
            val text = rendered.view.text as Spanned
            val content = text.toString()
            assertFalse("inline code must not add NBSP padding at ${fontSize}sp: $content", content.contains('\u00A0'))
            assertEquals(0, text.getSpans(0, text.length, NativeCodeSpan::class.java).size)
            assertTrue(
                "inline code must reserve horizontal padding in the layout at ${fontSize}sp",
                text.getSpans(0, text.length, MarkdownInlineCodePaddingSpan::class.java).size == 4,
            )

            val spans = text.getSpans(0, text.length, MarkdownInlineCodeSpan::class.java)
                .sortedBy { text.getSpanStart(it) }
            assertEquals(2, spans.size)
            assertEquals("projectId", text.spanText(spans[0]))
            assertEquals("collab", text.spanText(spans[1]))

            val layout = requireNotNull(rendered.view.layout)
            val inner = rendered.style.inlineHorizontalPadding.toFloat()
            val outer = rendered.style.inlineOuterGap.toFloat()
            for (span in spans) {
                val paint = TextPaint().apply { textSize = 32f }
                span.updateDrawState(paint)
                assertEquals("inline code must stay monospace", Typeface.MONOSPACE, paint.typeface)
                assertTrue("inline code must shrink relative to prose", paint.textSize < 32f)
                assertEquals("custom inline span must keep accent ink", AndroidColor.BLACK, paint.color)
                assertEquals("custom inline span must clear native bgColor", 0, paint.bgColor)
                val start = text.getSpanStart(span)
                val end = text.getSpanEnd(span)
                val glyphWidth = paint.measureText(text, start, end)
                val bounds = selectionBounds(layout, start, end)
                assertTrue(
                    "inline code must reserve inner padding plus outer gap at ${fontSize}sp: " +
                        "bounds=${bounds.width()} glyph=$glyphWidth inner=$inner outer=$outer",
                    bounds.width() >= glyphWidth + 2f * (inner + outer) - 1f,
                )
            }
        }
    }

    @Test
    fun inlineCodeKeepsTransparentBackgroundAndReservedWhitespace() {
        val rendered = render("see `projectId` here", 15f)
        val text = rendered.view.text as Spanned
        val layout = requireNotNull(rendered.view.layout)
        val span = text.getSpans(0, text.length, MarkdownInlineCodeSpan::class.java).single()
        val start = text.getSpanStart(span)
        val end = text.getSpanEnd(span)
        val line = layout.getLineForOffset(start)
        val bounds = selectionBounds(layout, start, end)
        val inner = rendered.style.inlineHorizontalPadding.toFloat()
        val outer = rendered.style.inlineOuterGap.toFloat()
        val bitmap = rendered.bitmap
        val midY = (layout.getLineTop(line) + layout.getLineBottom(line)) / 2

        assertTrue(
            "inline code must not paint a box fill at the left outer whitespace",
            isMagenta(bitmap.getPixel((bounds.left + outer / 2f).toInt(), midY)),
        )
        assertTrue(
            "inline code must not paint a box fill in the left inner padding",
            isMagenta(bitmap.getPixel((bounds.left + outer + inner / 2f).toInt(), midY)),
        )
        assertTrue(
            "inline code must not paint a box fill at the right outer whitespace",
            isMagenta(bitmap.getPixel((bounds.right - outer / 2f).toInt(), midY)),
        )
        assertTrue(
            "inline code must not paint a box fill in the right inner padding",
            isMagenta(bitmap.getPixel((bounds.right - outer - inner / 2f).toInt(), midY)),
        )

        var inkMinX = Int.MAX_VALUE
        var inkMaxX = -1
        val xStart = floor(bounds.left).toInt().coerceAtLeast(0)
        val xEnd = ceil(bounds.right).toInt().coerceAtMost(bitmap.width - 1)
        val yStart = layout.getLineTop(line).coerceAtLeast(0)
        val yEnd = layout.getLineBottom(line).coerceAtMost(bitmap.height - 1)
        for (y in yStart..yEnd) {
            for (x in xStart..xEnd) {
                if (isInk(bitmap.getPixel(x, y))) {
                    if (x < inkMinX) inkMinX = x
                    if (x > inkMaxX) inkMaxX = x
                }
            }
        }
        assertTrue("inline code glyphs must render inside the reserved area", inkMaxX >= inkMinX)
        assertTrue(
            "inline code ink must stay clear of the left padding: ink=$inkMinX limit=${bounds.left + outer + inner}",
            inkMinX >= bounds.left + outer + inner - 2f,
        )
        assertTrue(
            "inline code ink must stay clear of the right padding: ink=$inkMaxX limit=${bounds.right - outer - inner}",
            inkMaxX <= bounds.right - outer - inner + 2f,
        )
    }

    @Test
    fun codeBlockKeepsTransparentSurfaceBorderAndSpacing() {
        val rendered = render("before\n\n```kotlin\nval x = 1\n```\n\nafter", 15f)
        val text = rendered.view.text as Spanned
        val content = text.toString()
        assertFalse("code block must not add NBSP padding: $content", content.contains('\u00A0'))
        assertEquals("before\nval x = 1\nafter", content)
        assertEquals(0, text.getSpans(0, text.length, NativeCodeBlockSpan::class.java).size)
        assertTrue(text.getSpans(0, text.length, MarkdownBackgroundSpan::class.java).isNotEmpty())

        val blocks = text.getSpans(0, text.length, MarkdownCodeBlockSpan::class.java)
        assertEquals(1, blocks.size)
        assertEquals("val x = 1", text.spanText(blocks[0]))
        assertTrue("code block must keep its left inset", blocks[0].horizontalPadding > 0)
        assertTrue("code block padding must be measured", blocks[0].ascent != 0f || blocks[0].descent != 0f)

        val layout = requireNotNull(rendered.view.layout)
        assertEquals("code block must not leave extra blank lines", 3, layout.lineCount)

        val bitmap = rendered.bitmap
        var yellowCount = 0
        var blueCount = 0
        var minYellowX = bitmap.width
        var maxYellowX = -1
        var minYellowY = bitmap.height
        var maxYellowY = -1
        for (y in 0 until bitmap.height) {
            for (x in 0 until bitmap.width) {
                val pixel = bitmap.getPixel(x, y)
                if (isBlue(pixel)) blueCount++
                if (isYellow(pixel)) {
                    yellowCount++
                    if (x < minYellowX) minYellowX = x
                    if (x > maxYellowX) maxYellowX = x
                    if (y < minYellowY) minYellowY = y
                    if (y > maxYellowY) maxYellowY = y
                }
            }
        }
        assertEquals("code block surface must be transparent (no fill)", 0, blueCount)
        assertTrue("code block border must render", yellowCount > 0)
        assertTrue("code block border must have real height", maxYellowY - minYellowY > 10)
        assertTrue(
            "code block border must not cover the whole message",
            minYellowY > 0 && maxYellowY < bitmap.height - 1,
        )
        assertTrue(
            "code block corners must be rounded",
            isMagenta(bitmap.getPixel(minYellowX + 2, minYellowY + 2)),
        )
        val midY = (minYellowY + maxYellowY) / 2
        val leftEdge = (minYellowX..maxYellowX).first { x -> isYellow(bitmap.getPixel(x, midY)) }
        assertTrue("code block left border must render at mid height", leftEdge >= 0)
    }

    private fun Spanned.spanText(span: Any): String =
        subSequence(getSpanStart(span), getSpanEnd(span)).toString()

    @Suppress("DEPRECATION")
    private fun selectionBounds(layout: android.text.Layout, start: Int, end: Int): RectF {
        val path = Path()
        layout.getSelectionPath(start, end, path)
        return RectF().also { path.computeBounds(it, true) }
    }

    private fun render(markdown: String, fontSizeSp: Float): Rendered {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        lateinit var rendered: Rendered
        instrumentation.runOnMainSync {
            val context = instrumentation.targetContext
            val palette = MarkdownPalette(
                accent = Color(0xFF5B55E7),
                codeInk = Color(0xFF000000),
                preInk = Color(0xFFFFFFFF),
                border = Color(0xFFFFFF00),
            )
            val style = MarkdownStyle.create(context, palette)
            val view = MarkdownTextView(context).apply {
                layoutParams = ViewGroup.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                )
                setPadding(0, 0, 0, 0)
                setBackgroundColor(AndroidColor.TRANSPARENT)
                includeFontPadding = false
                setLineSpacing(0f, MARKDOWN_LINE_SPACING_MULTIPLIER)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, fontSizeSp)
                setTextColor(AndroidColor.BLACK)
            }
            buildMarkdown(context, style).setMarkdown(view, markdown)
            val widthSpec = View.MeasureSpec.makeMeasureSpec(1080, View.MeasureSpec.EXACTLY)
            val heightSpec = View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED)
            view.measure(widthSpec, heightSpec)
            view.layout(0, 0, view.measuredWidth, view.measuredHeight)
            val bitmap = Bitmap.createBitmap(
                view.measuredWidth.coerceAtLeast(1),
                view.measuredHeight.coerceAtLeast(1),
                Bitmap.Config.ARGB_8888,
            )
            val canvas = Canvas(bitmap)
            canvas.drawColor(AndroidColor.MAGENTA)
            view.draw(canvas)
            rendered = Rendered(view, bitmap, style)
        }
        return rendered
    }

    private fun isInk(pixel: Int): Boolean {
        val r = (pixel shr 16) and 0xFF
        val g = (pixel shr 8) and 0xFF
        val b = pixel and 0xFF
        return r < 90 && g < 120 && b < 90
    }

    private fun isBlue(pixel: Int): Boolean {
        val r = (pixel shr 16) and 0xFF
        val g = (pixel shr 8) and 0xFF
        val b = pixel and 0xFF
        return r < 80 && g < 80 && b > 150
    }

    private fun isYellow(pixel: Int): Boolean {
        val r = (pixel shr 16) and 0xFF
        val g = (pixel shr 8) and 0xFF
        val b = pixel and 0xFF
        return r > 90 && g > 90 && b < 180 && r > b + 10 && g > b + 10
    }

    private fun isMagenta(pixel: Int): Boolean {
        val r = (pixel shr 16) and 0xFF
        val g = (pixel shr 8) and 0xFF
        val b = pixel and 0xFF
        return r > 200 && g < 80 && b > 200
    }
}
