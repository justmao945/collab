package app.collab.ui

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color as AndroidColor
import android.graphics.Path
import android.graphics.RectF
import android.text.Layout
import android.text.Spanned
import android.text.TextPaint
import android.text.style.MetricAffectingSpan
import android.text.style.ReplacementSpan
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
 * Pixel + layout assertions for block spacing after tables and for inline-code inner padding plus
 * the unpainted outer gap that keeps the code text clear of surrounding prose. Inline code has a
 * transparent background, so the reserved whitespace must stay background-colored.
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

    @Suppress("DEPRECATION")
    @Test
    fun inlineCodeReservesPaddingWithoutPaintInEnglishCjkAndHeading() {
        for (markdown in listOf("see `projectId` here", "文字`代码`文字", "# 标题 `代码` 结尾")) {
            val rendered = render(markdown, 15f)
            val text = rendered.view.text as Spanned
            val span = text.getSpans(0, text.length, MarkdownInlineCodeSpan::class.java).single()
            val layout = requireNotNull(rendered.view.layout)
            val rect = selectionBounds(layout, text, span)
            val glyphWidth = measureCodeGlyphs(rendered.view, text, span)
            val line = layout.getLineForOffset(text.getSpanStart(span))
            assertInlineSpacing(
                rendered = rendered,
                rect = rect,
                glyphWidth = glyphWidth,
                originX = 0,
                inkTop = layout.getLineTop(line),
                inkBottom = layout.getLineBottom(line),
                label = markdown,
            )
        }
    }

    @Suppress("DEPRECATION")
    @Test
    fun inlineCodeReservesPaddingWithoutPaintInTableCell() {
        val rendered = render("| name | value |\n| --- | --- |\n| `projectId` | ok |", 15f)
        val text = rendered.view.text as Spanned
        val outerLayout = requireNotNull(rendered.view.layout)
        val table = text.getSpans(0, text.length, MarkdownTableSpan::class.java).single()
        val cellLayout = requireNotNull(table.cellLayout(1, 0))
        val cellText = cellLayout.text as Spanned
        val span = cellText.getSpans(0, cellText.length, MarkdownInlineCodeSpan::class.java).single()
        val rect = selectionBounds(cellLayout, cellText, span)
        val glyphWidth = measureCodeGlyphs(rendered.view, cellText, span)
        val cellPadding = rendered.style.tableCellPadding
        val tableLine = outerLayout.getLineForOffset(text.getSpanStart(table))
        val cellOriginX = table.columnLeft(0) + cellPadding
        val cellOriginY = outerLayout.getLineTop(tableLine) +
            table.rowTop(1) + rendered.style.tableCellVerticalPadding
        assertInlineSpacing(
            rendered = rendered,
            rect = rect,
            glyphWidth = glyphWidth,
            originX = cellOriginX,
            inkTop = cellOriginY + cellLayout.getLineTop(0),
            inkBottom = cellOriginY + cellLayout.getLineBottom(0),
            label = "table cell",
        )
    }

    @Test
    fun longInlineCodeWrapsAcrossLinesWithTransparentBackground() {
        val code = "abcdefghij".repeat(30)
        val rendered = render("prefix `$code` suffix", 15f)
        val text = rendered.view.text as Spanned
        assertEquals("prefix $code suffix", text.toString())
        val layout = requireNotNull(rendered.view.layout)
        assertTrue("long inline code must wrap", layout.lineCount > 1)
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

    private fun assertInlineSpacing(
        rendered: Rendered,
        rect: RectF,
        glyphWidth: Float,
        originX: Int,
        inkTop: Int,
        inkBottom: Int,
        label: String,
    ) {
        val inner = rendered.style.inlineHorizontalPadding.toFloat()
        val outer = rendered.style.inlineOuterGap.toFloat()
        val bitmap = rendered.bitmap
        val left = rect.left + originX
        val right = rect.right + originX
        val midY = ((inkTop + inkBottom) / 2).coerceIn(0, bitmap.height - 1)
        assertTrue(
            "$label reserved width must include inner padding and outer gap: " +
                "rect=${rect.width()} glyph=$glyphWidth inner=$inner outer=$outer",
            rect.width() >= glyphWidth + 2f * (inner + outer) - 1f,
        )
        assertTrue(
            "$label left inner padding must stay transparent",
            isMagenta(bitmap.getPixel((left + outer + inner / 2f).toInt(), midY)),
        )
        assertTrue(
            "$label right inner padding must stay transparent",
            isMagenta(bitmap.getPixel((right - outer - inner / 2f).toInt(), midY)),
        )
        assertTrue(
            "$label left outer gap must stay transparent",
            isMagenta(bitmap.getPixel((left + outer / 2f).toInt(), midY)),
        )
        assertTrue(
            "$label right outer gap must stay transparent",
            isMagenta(bitmap.getPixel((right - outer / 2f).toInt(), midY)),
        )
        assertFalse(
            "$label left padding must be background, not ink",
            isInk(bitmap.getPixel((left + outer + inner / 2f).toInt(), midY)),
        )
        var inkMinX = Int.MAX_VALUE
        var inkMaxX = -1
        val xStart = floor(left).toInt().coerceAtLeast(0)
        val xEnd = ceil(right).toInt().coerceAtMost(bitmap.width - 1)
        val yStart = inkTop.coerceAtLeast(0)
        val yEnd = inkBottom.coerceAtMost(bitmap.height - 1)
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
            "$label left padding must stay clear of code ink: " +
                "ink=${inkMinX - originX} limit=${rect.left + outer + inner}",
            inkMinX - originX >= rect.left + outer + inner - 2f,
        )
        assertTrue(
            "$label right padding must stay clear of code ink: " +
                "ink=${inkMaxX - originX} limit=${rect.right - outer - inner}",
            inkMaxX - originX <= rect.right - outer - inner + 2f,
        )
    }

    @Suppress("DEPRECATION")
    private fun selectionBounds(layout: Layout, text: Spanned, span: Any): RectF {
        val path = Path()
        layout.getSelectionPath(text.getSpanStart(span), text.getSpanEnd(span), path)
        return RectF().also { path.computeBounds(it, true) }
    }

    private fun measureCodeGlyphs(view: MarkdownTextView, text: Spanned, span: MarkdownInlineCodeSpan): Float {
        val start = text.getSpanStart(span)
        val end = text.getSpanEnd(span)
        val paint = TextPaint(view.paint)
        for (style in text.getSpans(start, end, MetricAffectingSpan::class.java)) {
            if (style !is ReplacementSpan) style.updateMeasureState(paint)
        }
        return paint.measureText(text, start, end)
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

    private fun isMagenta(pixel: Int): Boolean {
        val r = (pixel shr 16) and 0xFF
        val g = (pixel shr 8) and 0xFF
        val b = pixel and 0xFF
        return r > 200 && g < 80 && b > 200
    }
}
