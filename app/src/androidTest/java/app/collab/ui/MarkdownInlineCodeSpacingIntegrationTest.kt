package app.collab.ui

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color as AndroidColor
import android.graphics.Path
import android.graphics.RectF
import android.graphics.Typeface
import android.text.Layout
import android.text.SpannableStringBuilder
import android.text.Spanned
import android.text.StaticLayout
import android.text.TextPaint
import android.text.style.MetricAffectingSpan
import android.text.style.ReplacementSpan
import android.util.TypedValue
import android.view.View
import android.view.ViewGroup
import androidx.compose.ui.graphics.Color
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import kotlin.math.abs
import kotlin.math.ceil
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

/**
 * Pixel + layout assertions for inline code: medium body typeface, body text size, codeInk color,
 * no background fill and no painted horizontal padding, real spaces preserved in the text,
 * native wrapping at normal break opportunities, long-token wrapping inside the line width, and
 * trailing CJK punctuation staying off the start of a line.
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
    fun inlineCodeUsesBodyMediumTypefaceWithoutPaddingOrBackground() {
        for (markdown in listOf("see `projectId` here", "文字`代码`文字", "# 标题 `代码` 结尾")) {
            val rendered = render(markdown, 15f)
            val text = rendered.view.text as Spanned
            val span = text.getSpans(0, text.length, MarkdownInlineCodeTextSpan::class.java).single()
            val start = text.getSpanStart(span)
            val end = text.getSpanEnd(span)
            val basePaint = TextPaint(rendered.view.paint)
            for (style in text.getSpans(start, end, MetricAffectingSpan::class.java)) {
                if (style !is MarkdownInlineCodeTextSpan) style.updateMeasureState(basePaint)
            }
            val paint = TextPaint(basePaint)
            span.updateMeasureState(paint)
            assertEquals(
                "inline code must use the medium body typeface: $markdown",
                Typeface.create(MARKDOWN_MEDIUM_FAMILY, Typeface.NORMAL),
                paint.typeface,
            )
            assertTrue(
                "inline code must not be monospace: $markdown",
                paint.typeface != Typeface.MONOSPACE,
            )
            assertEquals(
                "inline code must preserve the surrounding text size: $markdown",
                basePaint.textSize,
                paint.textSize,
                0.01f,
            )
            assertEquals("inline code must use codeInk", rendered.style.codeInk, paint.color)
            assertEquals("inline code must paint no background", 0, paint.bgColor)

            val layout = requireNotNull(rendered.view.layout)
            val bounds = selectionBounds(layout, start, end)
            val glyphWidth = paint.measureText(text, start, end)
            assertTrue(
                "inline code must keep its normal glyph advance without painted padding: " +
                    "bounds=${bounds.width()} glyph=$glyphWidth markdown=$markdown",
                abs(bounds.width() - glyphWidth) <= 1.5f,
            )
            assertTrue(
                "inline code must stay within the layout width: bounds=$bounds width=${layout.width}",
                bounds.left >= -0.5f && bounds.right <= layout.width + 0.5f,
            )
        }
    }

    @Test
    fun inlineCodeInTableCellUsesBodyMediumInkWithoutBackground() {
        val rendered = render("| name | value |\n| --- | --- |\n| `projectId` | ok |", 15f)
        val text = rendered.view.text as Spanned
        val table = text.getSpans(0, text.length, MarkdownTableSpan::class.java).single()
        val cellLayout = requireNotNull(table.cellLayout(1, 0))
        val cellText = cellLayout.text as Spanned
        assertEquals("projectId", cellText.toString())
        assertFalse(
            "table cell inline code must not contain NBSP",
            cellText.any { it == '\u00A0' },
        )
        val span = cellText.getSpans(0, cellText.length, MarkdownInlineCodeTextSpan::class.java).single()
        val paint = TextPaint(cellLayout.paint)
        span.updateMeasureState(paint)
        assertEquals(
            "table cell inline code must use the medium body typeface",
            Typeface.create(MARKDOWN_MEDIUM_FAMILY, Typeface.NORMAL),
            paint.typeface,
        )
        assertTrue("table cell inline code must not be monospace", paint.typeface != Typeface.MONOSPACE)
        assertEquals("table cell inline code must use codeInk", rendered.style.codeInk, paint.color)
        assertEquals(
            "table cell inline code must keep the body text size",
            cellLayout.paint.textSize,
            paint.textSize,
            0.01f,
        )
        assertEquals("table cell inline code must paint no background", 0, paint.bgColor)
        val start = cellText.getSpanStart(span)
        val end = cellText.getSpanEnd(span)
        val bounds = selectionBounds(cellLayout, start, end)
        val glyphWidth = paint.measureText(cellText, start, end)
        assertTrue(
            "cell inline code must keep its normal glyph advance without painted padding: " +
                "bounds=${bounds.width()} glyph=$glyphWidth",
            abs(bounds.width() - glyphWidth) <= 1.5f,
        )
        assertTrue(
            "cell inline code must stay inside the cell width: bounds=$bounds width=${cellLayout.width}",
            bounds.left >= -0.5f && bounds.right <= cellLayout.width + 0.5f,
        )
    }

    @Test
    fun inlineCodeSpacesStayNormalAndWrapAtSpaces() {
        val rendered = render("run `foo bar` now", 15f)
        val text = rendered.view.text as Spanned
        assertFalse(
            "inline code must not rewrite spaces to NBSP",
            text.any { it == '\u00A0' },
        )
        val span = text.getSpans(0, text.length, MarkdownInlineCodeTextSpan::class.java).single()
        assertEquals("foo bar", text.subSequence(text.getSpanStart(span), text.getSpanEnd(span)).toString())
        assertEquals("run foo bar now", text.toString())

        val narrow = render("run `foo bar` now", 15f, widthPx = 200)
        val narrowText = narrow.view.text as Spanned
        assertEquals("run foo bar now", narrowText.toString())
        assertFalse("narrow inline code must not contain NBSP", narrowText.any { it == '\u00A0' })
        val narrowLayout = requireNotNull(narrow.view.layout)
        assertTrue("inline code with spaces must wrap at native break opportunities", narrowLayout.lineCount > 1)
        for (line in 0 until narrowLayout.lineCount) {
            assertTrue(
                "line right must stay inside the width: ${narrowLayout.getLineRight(line)} > ${narrowLayout.width}",
                narrowLayout.getLineRight(line) <= narrowLayout.width + 1f,
            )
            assertTrue(
                "line left must stay inside the width: ${narrowLayout.getLineLeft(line)}",
                narrowLayout.getLineLeft(line) >= -1f,
            )
        }
    }

    @Test
    fun inlineCodeCjkParagraphKeepsClosingPunctuationOffLineStart() {
        val paragraph = "当前唯一项目 `craft` 的活跃子代理数为 0，位于节点 `just-lecoo-minipro`。（`craft`）"
        val rendered = render(paragraph, 15f, widthPx = 900)
        val text = rendered.view.text as Spanned
        val layout = requireNotNull(rendered.view.layout)
        assertTrue("paragraph must wrap on the test width", layout.lineCount > 1)
        assertFalse("inline code must not rewrite text to NBSP", text.any { it == '\u00A0' })
        val spans = text.getSpans(0, text.length, MarkdownInlineCodeTextSpan::class.java)
            .sortedBy { text.getSpanStart(it) }
        assertEquals(3, spans.size)
        assertEquals("craft", text.spanText(spans[0]))
        assertEquals("just-lecoo-minipro", text.spanText(spans[1]))
        assertEquals("craft", text.spanText(spans[2]))
        for (span in spans) {
            val start = text.getSpanStart(span)
            val end = text.getSpanEnd(span)
            for (index in start until end) {
                val line = layout.getLineForOffset(index)
                val x = layout.getPrimaryHorizontal(index)
                assertTrue(
                    "inline code char $index must stay on screen: x=$x width=${layout.width}",
                    x >= -0.5f && x <= layout.width + 0.5f,
                )
                assertTrue(
                    "inline code char $index must lie inside its line bounds",
                    index >= layout.getLineStart(line) && index < layout.getLineEnd(line),
                )
            }
        }
        for (index in text.indices) {
            if (text[index] in "，。：）") {
                assertTrue(
                    "closing CJK punctuation '${text[index]}' must not start a line",
                    layout.getLineStart(layout.getLineForOffset(index)) != index,
                )
            }
        }
        for (line in 0 until layout.lineCount) {
            assertTrue(
                "line right must stay inside the width: ${layout.getLineRight(line)} > ${layout.width}",
                layout.getLineRight(line) <= layout.width + 1f,
            )
            assertTrue(
                "line left must stay inside the width: ${layout.getLineLeft(line)}",
                layout.getLineLeft(line) >= -1f,
            )
        }
    }

    @Test
    fun longInlineCodeWrapsNativelyAcrossLines() {
        val code = "abcdefghij".repeat(30)
        val rendered = render("prefix `$code` suffix", 15f)
        val text = rendered.view.text as Spanned
        assertEquals("prefix $code suffix", text.toString())
        assertFalse("long inline code must not contain NBSP", text.any { it == '\u00A0' })
        val span = text.getSpans(0, text.length, MarkdownInlineCodeTextSpan::class.java).single()
        val layout = requireNotNull(rendered.view.layout)
        assertTrue("over-wide inline code must wrap", layout.lineCount > 1)

        val codePaint = TextPaint(rendered.view.paint)
        span.updateMeasureState(codePaint)
        val codeWidth = codePaint.measureText(code)
        val expectedLines = ceil(codeWidth / layout.width).toInt()
        assertTrue(
            "long inline code must span at least $expectedLines lines: ${layout.lineCount}",
            layout.lineCount >= expectedLines,
        )
        for (line in 0 until layout.lineCount) {
            assertTrue(
                "line $line right must stay inside width: ${layout.getLineRight(line)} > ${layout.width}",
                layout.getLineRight(line) <= layout.width + 1f,
            )
            assertTrue(
                "line $line left must stay inside width: ${layout.getLineLeft(line)}",
                layout.getLineLeft(line) >= -1f,
            )
            if (line + 1 < layout.lineCount) {
                assertTrue(
                    "lines must not overlap or leave giant gaps between line $line and ${line + 1}: " +
                        "${layout.getLineBottom(line)} vs ${layout.getLineTop(line + 1)}",
                    abs(layout.getLineBottom(line) - layout.getLineTop(line + 1)) <= 2,
                )
            }
        }
        for (index in text.indices) {
            val x = layout.getPrimaryHorizontal(index)
            assertTrue(
                "char $index must stay within [0, width]: x=$x width=${layout.width}",
                x >= -0.5f && x <= layout.width + 0.5f,
            )
        }
        val reference = StaticLayout.Builder.obtain(
            copyWithoutReplacementSpans(text),
            0,
            text.length,
            TextPaint(rendered.view.paint),
            layout.width,
        )
            .setIncludePad(false)
            .setLineSpacing(0f, MARKDOWN_LINE_SPACING_MULTIPLIER)
            .setHyphenationFrequency(Layout.HYPHENATION_FREQUENCY_NONE)
            .build()
        assertTrue(
            "wrapped layout height must match a normal text layout without giant gaps: " +
                "${layout.height} vs ${reference.height} (${layout.lineCount} lines)",
            layout.height <= reference.height + 1,
        )
    }

    private fun copyWithoutReplacementSpans(source: Spanned): Spanned {
        val copy = SpannableStringBuilder(source.toString())
        for (span in source.getSpans(0, source.length, Any::class.java)) {
            if (span is ReplacementSpan) continue
            val start = source.getSpanStart(span)
            val end = source.getSpanEnd(span)
            if (start >= 0 && end >= 0) copy.setSpan(span, start, end, source.getSpanFlags(span))
        }
        return copy
    }

    @Suppress("DEPRECATION")
    private fun selectionBounds(layout: Layout, start: Int, end: Int): RectF {
        val path = Path()
        layout.getSelectionPath(start, end, path)
        return RectF().also { path.computeBounds(it, true) }
    }

    private fun Spanned.spanText(span: Any): String =
        subSequence(getSpanStart(span), getSpanEnd(span)).toString()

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
                hyphenationFrequency = Layout.HYPHENATION_FREQUENCY_NONE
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
}
