package app.collab.ui

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color as AndroidColor
import android.graphics.Path
import android.graphics.RectF
import android.graphics.Typeface
import android.text.Layout
import android.text.Spanned
import android.text.TextPaint
import android.text.style.MetricAffectingSpan
import android.util.TypedValue
import android.view.View
import android.view.ViewGroup
import androidx.compose.ui.graphics.Color
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import kotlin.math.ceil
import kotlin.math.floor
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

/**
 * Pixel + layout assertions for inline code: body typeface, no background, 2dp horizontal
 * padding per side, whole-token line breaking (no mid-token split), NBSP for spaces inside a
 * token, and trailing CJK punctuation staying on the token's line.
 */
@RunWith(AndroidJUnit4::class)
class MarkdownInlineCodeSpacingIntegrationTest {
    private class Rendered(val view: MarkdownTextView, val bitmap: Bitmap, val style: MarkdownStyle)

    @Test
    fun tableGapLivesInCardLayoutAndDisappearsForFinalTable() {
        val tableWithAfter = render("| a | b |\n| --- | --- |\n| 1 | 2 |\n\nafter", 15f)
        val tableText = tableWithAfter.view.text as Spanned
        val table = tableText.getSpans(0, tableText.length, MarkdownTableSpan::class.java).single()
        assertTrue(
            "tables must not use MarkdownSpacingSpan",
            tableText.getSpans(0, tableText.length, MarkdownSpacingSpan::class.java).isEmpty(),
        )
        val tableLayout = requireNotNull(tableWithAfter.view.layout)
        val tableLine = tableLayout.getLineForOffset(tableText.getSpanStart(table))
        val tableTop = tableLayout.getLineTop(tableLine)
        val paragraphLine = tableLayout.getLineForOffset(tableText.getSpanEnd(table))
        val gap = tableLayout.getLineTop(paragraphLine) - (tableTop + table.cardHeight())
        val expected = tableWithAfter.style.paragraphSpacing
        assertTrue(
            "table gap must match paragraphSpacing: gap=$gap expected=$expected",
            gap in (expected - 3)..(expected + 3),
        )
        assertTrue("paragraph must start on its own line after the table", paragraphLine > tableLine)

        val tableOnly = render("| a | b |\n| --- | --- |\n| 1 | 2 |", 15f)
        val onlyText = tableOnly.view.text as Spanned
        val onlyTable = onlyText.getSpans(0, onlyText.length, MarkdownTableSpan::class.java).single()
        assertTrue(
            "a final table must not add trailing spacing",
            onlyText.getSpans(0, onlyText.length, MarkdownSpacingSpan::class.java).isEmpty(),
        )
        val onlyLayout = requireNotNull(tableOnly.view.layout)
        val onlyHeight = onlyLayout.getLineBottom(onlyLayout.lineCount - 1) -
            onlyLayout.getLineTop(0)
        assertTrue(
            "final table must not add a trailing gap: height=$onlyHeight " +
                "card=${onlyTable.cardHeight()}",
            onlyHeight in (onlyTable.cardHeight() - 2)..(onlyTable.cardHeight() + 2),
        )

        val codeWithAfter = render("before\n\n```kotlin\nval x = 1\n```\n\nafter", 15f)
        val codeText = codeWithAfter.view.text as Spanned
        val codeBlock = codeText.getSpans(0, codeText.length, MarkdownCodeBlockSpan::class.java).single()
        val codeSpacing = codeText.getSpans(0, codeText.length, MarkdownSpacingSpan::class.java)
            .single {
                it.bottomSpacing > 0 &&
                    codeText.getSpanStart(it) == codeText.getSpanStart(codeBlock) &&
                    codeText.getSpanEnd(it) == codeText.getSpanEnd(codeBlock)
            }
        assertEquals(
            "table gap must match code-block-to-paragraph spacing",
            codeSpacing.bottomSpacing,
            expected,
        )
    }

    @Test
    fun inlineCodeUsesBodyTypefaceAndSmallPaddingInEnglishCjkAndHeading() {
        val density = InstrumentationRegistry.getInstrumentation()
            .targetContext.resources.displayMetrics.density
        for (markdown in listOf("see `projectId` here", "文字`代码`文字", "# 标题 `代码` 结尾")) {
            val rendered = render(markdown, 15f)
            val text = rendered.view.text as Spanned
            val span = text.getSpans(0, text.length, MarkdownInlineCodeSpan::class.java).single()
            assertTrue(
                "inline code must use the body typeface, not monospace: $markdown",
                span.typeface != Typeface.MONOSPACE,
            )
            val padding = rendered.style.inlineCodeHorizontalPadding.toFloat()
            assertEquals(
                "inline code padding must be 2dp per side: $padding",
                2f * density,
                padding,
                1f,
            )
            val layout = requireNotNull(rendered.view.layout)
            val bounds = selectionBounds(layout, text, span)
            val glyphWidth = measureCodeGlyphs(rendered.view, text, span)
            assertTrue(
                "inline code must reserve only ~padding per side: " +
                    "bounds=${bounds.width()} glyph=$glyphWidth padding=$padding markdown=$markdown",
                bounds.width() >= glyphWidth + 2f * padding - 1f &&
                    bounds.width() <= glyphWidth + 2f * padding + 2f,
            )
            val line = layout.getLineForOffset(text.getSpanStart(span))
            assertNoBackgroundPaint(
                rendered = rendered,
                rect = bounds,
                glyphWidth = glyphWidth,
                originX = 0,
                lineTop = layout.getLineTop(line),
                lineBottom = layout.getLineBottom(line),
                label = markdown,
            )
        }
    }

    @Test
    fun inlineCodeInTableCellHasNoBackgroundAndSmallPadding() {
        val rendered = render("| name | value |\n| --- | --- |\n| `projectId` | ok |", 15f)
        val text = rendered.view.text as Spanned
        val outerLayout = requireNotNull(rendered.view.layout)
        val table = text.getSpans(0, text.length, MarkdownTableSpan::class.java).single()
        val cellLayout = requireNotNull(table.cellLayout(1, 0))
        val cellText = cellLayout.text as Spanned
        val span = cellText.getSpans(0, cellText.length, MarkdownInlineCodeSpan::class.java).single()
        assertTrue("table cell inline code must use body typeface", span.typeface != Typeface.MONOSPACE)
        val rect = selectionBounds(cellLayout, cellText, span)
        val glyphWidth = measureCodeGlyphs(rendered.view, cellText, span)
        val padding = rendered.style.inlineCodeHorizontalPadding.toFloat()
        assertEquals("cell inline code padding must be 2dp per side", 2f * cellDensity(), padding, 1f)
        assertTrue(
            "cell inline code must reserve only ~padding per side: " +
                "rect=${rect.width()} glyph=$glyphWidth padding=$padding",
            rect.width() >= glyphWidth + 2f * padding - 1f &&
                rect.width() <= glyphWidth + 2f * padding + 2f,
        )
        val cellPadding = rendered.style.tableCellPadding
        val tableLine = outerLayout.getLineForOffset(text.getSpanStart(table))
        val cellOriginX = table.columnLeft(0) + cellPadding
        val cellOriginY = outerLayout.getLineTop(tableLine) +
            table.rowTop(1) + rendered.style.tableCellVerticalPadding
        assertNoBackgroundPaint(
            rendered = rendered,
            rect = rect,
            glyphWidth = glyphWidth,
            originX = cellOriginX,
            lineTop = cellOriginY + cellLayout.getLineTop(0),
            lineBottom = cellOriginY + cellLayout.getLineBottom(0),
            label = "table cell",
        )
    }

    @Test
    fun inlineCodeSpacesBecomeNbspWithinToken() {
        val rendered = render("run `foo bar` now", 15f)
        val text = rendered.view.text as Spanned
        val span = text.getSpans(0, text.length, MarkdownInlineCodeSpan::class.java).single()
        val start = text.getSpanStart(span)
        val end = text.getSpanEnd(span)
        assertEquals("foo\u00A0bar", text.subSequence(start, end).toString())
        assertEquals("run foo\u00A0bar now", text.toString())
        assertFalse(
            "inline code token must not contain a breakable space",
            text.subSequence(start, end).any { it == ' ' },
        )
    }

    @Test
    fun inlineCodeTokenStaysWholeWithTrailingCjkPunctuation() {
        val paragraph = "当前唯一项目 `craft` 的活跃子代理数为 0，位于节点 `just-lecoo-minipro`："
        val rendered = render(paragraph, 15f, widthPx = 900)
        val text = rendered.view.text as Spanned
        val layout = requireNotNull(rendered.view.layout)
        assertTrue("paragraph must wrap on the test width", layout.lineCount > 1)
        val spans = text.getSpans(0, text.length, MarkdownInlineCodeSpan::class.java)
            .sortedBy { text.getSpanStart(it) }
        assertEquals(2, spans.size)
        assertEquals("craft", text.spanText(spans[0]))
        assertEquals("just-lecoo-minipro", text.spanText(spans[1]))
        for (span in spans) {
            val start = text.getSpanStart(span)
            val end = text.getSpanEnd(span)
            assertFalse(
                "inline code token must not contain breakable spaces",
                text.subSequence(start, end).any { it == ' ' },
            )
            assertEquals(
                "inline code token ${text.spanText(span)} must stay on one line",
                layout.getLineForOffset(start),
                layout.getLineForOffset(end - 1),
            )
        }
        val colon = text.indexOf('：')
        assertTrue("trailing colon must follow the token", colon >= text.getSpanEnd(spans[1]))
        assertEquals(
            "trailing ： must not start a line",
            layout.getLineForOffset(text.getSpanEnd(spans[1]) - 1),
            layout.getLineForOffset(colon),
        )
        assertTrue(
            "trailing ： must not sit at the line start",
            layout.getLineStart(layout.getLineForOffset(colon)) != colon,
        )
    }

    @Test
    fun longInlineCodeWrapsAcrossLinesAsLastResort() {
        val code = "abcdefghij".repeat(30)
        val rendered = render("prefix `$code` suffix", 15f)
        val text = rendered.view.text as Spanned
        assertEquals("prefix $code suffix", text.toString())
        val layout = requireNotNull(rendered.view.layout)
        assertTrue("over-wide inline code must wrap", layout.lineCount > 1)
        var inkedLines = 0
        for (line in 0 until layout.lineCount) {
            val top = layout.getLineTop(line).coerceAtLeast(0)
            val bottom = layout.getLineBottom(line).coerceAtMost(rendered.bitmap.height)
            var lineHasInk = false
            for (y in top until bottom) {
                for (x in 0 until rendered.bitmap.width) {
                    if (isInk(rendered.bitmap.getPixel(x, y))) {
                        lineHasInk = true
                        break
                    }
                }
                if (lineHasInk) break
            }
            if (lineHasInk) inkedLines++
        }
        assertTrue("wrapped inline code must keep rendering: $inkedLines/${layout.lineCount}", inkedLines >= 2)
    }

    private fun cellDensity(): Float = InstrumentationRegistry.getInstrumentation()
        .targetContext.resources.displayMetrics.density

    private fun assertNoBackgroundPaint(
        rendered: Rendered,
        rect: RectF,
        glyphWidth: Float,
        originX: Int,
        lineTop: Int,
        lineBottom: Int,
        label: String,
    ) {
        val padding = rendered.style.inlineCodeHorizontalPadding.toFloat()
        val bitmap = rendered.bitmap
        val left = rect.left + originX
        val right = rect.right + originX
        val midY = ((lineTop + lineBottom) / 2).coerceIn(0, bitmap.height - 1)
        assertTrue(
            "$label left padding must leave the background untouched",
            isMagenta(bitmap.getPixel((left + padding / 2f).toInt(), midY)),
        )
        assertTrue(
            "$label right padding must leave the background untouched",
            isMagenta(bitmap.getPixel((right - padding / 2f).toInt(), midY)),
        )
        var inkMinX = Int.MAX_VALUE
        var inkMaxX = -1
        val xStart = floor(left + padding).toInt().coerceAtLeast(0)
        val xEnd = ceil(right - padding).toInt().coerceAtMost(bitmap.width - 1)
        val yStart = lineTop.coerceAtLeast(0)
        val yEnd = lineBottom.coerceAtMost(bitmap.height - 1)
        for (y in yStart..yEnd) {
            for (x in xStart..xEnd) {
                if (isInk(bitmap.getPixel(x, y))) {
                    if (x < inkMinX) inkMinX = x
                    if (x > inkMaxX) inkMaxX = x
                }
            }
        }
        assertTrue("$label code glyphs must render inside the reserved area", inkMaxX >= inkMinX)
        assertTrue(
            "$label padding must stay clear of code ink: " +
                "ink=${inkMinX - originX} limit=${rect.left + padding} glyph=$glyphWidth",
            inkMinX - originX >= rect.left + padding - 2f,
        )
        assertTrue(
            "$label right padding must stay clear of code ink: " +
                "ink=${inkMaxX - originX} limit=${rect.right - padding}",
            inkMaxX - originX <= rect.right - padding + 2f,
        )
    }

    @Suppress("DEPRECATION")
    private fun selectionBounds(layout: Layout, text: Spanned, span: Any): RectF {
        val path = Path()
        layout.getSelectionPath(text.getSpanStart(span), text.getSpanEnd(span), path)
        return RectF().also { path.computeBounds(it, true) }
    }

    private fun Spanned.spanText(span: Any): String =
        subSequence(getSpanStart(span), getSpanEnd(span)).toString()

    private fun measureCodeGlyphs(view: MarkdownTextView, text: Spanned, span: MarkdownInlineCodeSpan): Float {
        val start = text.getSpanStart(span)
        val end = text.getSpanEnd(span)
        val paint = TextPaint(view.paint)
        for (style in text.getSpans(start, end, MetricAffectingSpan::class.java)) {
            if (style !is MarkdownInlineCodeSpan) style.updateMeasureState(paint)
        }
        paint.typeface = span.typeface
        return paint.measureText(text, start, end)
    }

    private fun render(markdown: String, fontSizeSp: Float, widthPx: Int = 1080): Rendered {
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
            val widthSpec = View.MeasureSpec.makeMeasureSpec(widthPx, View.MeasureSpec.EXACTLY)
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

    private fun isMagenta(pixel: Int): Boolean {
        val r = (pixel shr 16) and 0xFF
        val g = (pixel shr 8) and 0xFF
        val b = pixel and 0xFF
        return r > 200 && g < 80 && b > 200
    }
}
