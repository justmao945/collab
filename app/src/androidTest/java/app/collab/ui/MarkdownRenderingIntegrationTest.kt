package app.collab.ui

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color as AndroidColor
import android.graphics.Path
import android.graphics.RectF
import android.text.Spanned
import android.text.TextPaint
import android.util.TypedValue
import android.view.View
import android.widget.TextView
import androidx.compose.ui.graphics.Color
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import io.noties.markwon.core.spans.CodeBlockSpan as NativeCodeBlockSpan
import io.noties.markwon.core.spans.CodeSpan as NativeCodeSpan
import kotlin.math.ceil
import kotlin.math.floor
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

/**
 * Regression coverage for the rendered Markdown spans and pixels, not just span geometry math.
 * It guards against stock CorePlugin code spans/visitors sneaking back in (for example after R8
 * class merging reorders Markwon plugins) and checks that inline boxes are compact and rounded.
 */
@RunWith(AndroidJUnit4::class)
class MarkdownRenderingIntegrationTest {
    private class Rendered(val view: TextView, val bitmap: Bitmap)

    @Test
    fun inlineCodeReplacesCoreSpansWithCompactSeparatedBoxes() {
        for (fontSize in listOf(13f, 18f)) {
            val rendered = render("see `projectId` here\n\nand `collab` now", fontSize)
            val text = rendered.view.text as Spanned
            val content = text.toString()
            assertFalse("inline code must not add NBSP padding at ${fontSize}sp: $content", content.contains('\u00A0'))
            assertEquals(0, text.getSpans(0, text.length, NativeCodeSpan::class.java).size)
            assertTrue(text.getSpans(0, text.length, MarkdownBackgroundSpan::class.java).isNotEmpty())

            val spans = text.getSpans(0, text.length, MarkdownInlineCodeSpan::class.java)
                .sortedBy { text.getSpanStart(it) }
            assertEquals(2, spans.size)
            assertEquals("projectId", text.spanText(spans[0]))
            assertEquals("collab", text.spanText(spans[1]))

            val paint = TextPaint().apply { textSize = 32f }
            spans[0].updateDrawState(paint)
            assertEquals("custom inline span must clear native bgColor", 0, paint.bgColor)

            val layout = requireNotNull(rendered.view.layout)
            val boxes = spans.map { span ->
                val line = layout.getLineForOffset(text.getSpanStart(span))
                val baseline = layout.getLineBaseline(line).toFloat()
                val top = baseline + span.ascent - span.verticalPadding
                val bottom = baseline + span.descent + span.verticalPadding
                val lineTop = layout.getLineTop(line).toFloat()
                val lineBottom = layout.getLineBottom(line).toFloat()
                assertTrue(
                    "inline box must be shorter than the line at ${fontSize}sp: " +
                        "box=${bottom - top} line=${lineBottom - lineTop}",
                    bottom - top < (lineBottom - lineTop) * 0.9f,
                )
                Box(top, bottom)
            }
            assertTrue(
                "adjacent inline boxes must not touch at ${fontSize}sp: " +
                    "bottom=${boxes[0].bottom} nextTop=${boxes[1].top}",
                boxes[0].bottom < boxes[1].top,
            )
        }
    }

    @Suppress("DEPRECATION")
    @Test
    fun inlineCodeDrawsRoundedCustomBoxWithPaddingAndNoFullLineSlab() {
        val rendered = render("see `projectId` here", 15f)
        val text = rendered.view.text as Spanned
        val span = text.getSpans(0, text.length, MarkdownInlineCodeSpan::class.java).single()
        val layout = requireNotNull(rendered.view.layout)
        val start = text.getSpanStart(span)
        val end = text.getSpanEnd(span)
        val line = layout.getLineForOffset(start)
        val baseline = layout.getLineBaseline(line).toFloat()
        val boxTop = baseline + span.ascent - span.verticalPadding
        val boxBottom = baseline + span.descent + span.verticalPadding
        val path = Path()
        layout.getSelectionPath(start, end, path)
        val textBounds = RectF()
        path.computeBounds(textBounds, true)
        val boxLeft = (textBounds.left - span.horizontalPadding).coerceAtLeast(0f)
        val boxRight = (textBounds.right + span.horizontalPadding)
            .coerceAtMost(layout.width.toFloat())
        val bitmap = rendered.bitmap
        val midY = ((boxTop + boxBottom) / 2f).toInt()

        assertTrue("box must render at all", greenWidth(bitmap, boxLeft, boxRight, midY) > 0)
        val leftPaddingX = ((boxLeft + textBounds.left) / 2f).toInt()
        val rightPaddingX = ((textBounds.right + boxRight) / 2f).toInt()
        assertTrue("left inline padding must be painted", isGreen(bitmap.getPixel(leftPaddingX, midY)))
        assertTrue("right inline padding must be painted", isGreen(bitmap.getPixel(rightPaddingX, midY)))

        val midWidth = paintedWidth(bitmap, boxLeft, boxRight, midY)
        var topGreenRow = -1
        for (y in floor(boxTop).toInt()..midY) {
            if (greenWidth(bitmap, boxLeft, boxRight, y) > 0) {
                topGreenRow = y
                break
            }
        }
        assertTrue("inline box top row must render", topGreenRow >= 0)
        val topWidth = paintedWidth(bitmap, boxLeft, boxRight, topGreenRow)
        assertTrue(
            "inline box must have rounded corners: topWidth=$topWidth midWidth=$midWidth",
            topWidth in 1 until (midWidth - 2),
        )
        assertTrue("inline box must not fill the row: $midWidth/${bitmap.width}", midWidth < bitmap.width * 0.8f)

        val belowY = ceil(boxBottom).toInt() + 3
        if (belowY < layout.getLineBottom(line) - 1) {
            val x = ((boxLeft + boxRight) / 2f).toInt()
            assertTrue(
                "native full-line code background leaked below the custom inline box",
                isMagenta(bitmap.getPixel(x, belowY)),
            )
        }
        val aboveY = floor(boxTop).toInt() - 3
        if (aboveY > layout.getLineTop(line) + 1) {
            val x = ((boxLeft + boxRight) / 2f).toInt()
            assertTrue(
                "native full-line code background leaked above the custom inline box",
                isMagenta(bitmap.getPixel(x, aboveY)),
            )
        }
    }

    @Test
    fun codeBlockReplacesCoreVisitorWithCompactSurfaceAndSpacing() {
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
        var blueCount = 0
        var yellowCount = 0
        var minBlueY = bitmap.height
        var maxBlueY = -1
        for (y in 0 until bitmap.height) {
            for (x in 0 until bitmap.width) {
                val pixel = bitmap.getPixel(x, y)
                if (isBlue(pixel)) {
                    blueCount++
                    if (y < minBlueY) minBlueY = y
                    if (y > maxBlueY) maxBlueY = y
                }
                if (isYellow(pixel)) yellowCount++
            }
        }
        assertTrue("code block surface must render", blueCount > 0)
        assertTrue("code block border must render", yellowCount > 0)
        assertTrue("code block surface must render inside one line", maxBlueY - minBlueY > 10)
        assertTrue("code block surface must not cover the whole message", minBlueY > 0 && maxBlueY < bitmap.height - 1)

        val midY = (minBlueY + maxBlueY) / 2
        val midWidth = paintedWidth(bitmap, 0f, bitmap.width.toFloat(), midY)
        val topWidth = paintedWidth(bitmap, 0f, bitmap.width.toFloat(), minBlueY + 1)
        assertTrue(
            "code block surface must be rounded: topWidth=$topWidth midWidth=$midWidth",
            topWidth < midWidth - 2,
        )
    }

    private data class Box(val top: Float, val bottom: Float)

    private fun Spanned.spanText(span: Any): String =
        subSequence(getSpanStart(span), getSpanEnd(span)).toString()

    private fun render(markdown: String, fontSizeSp: Float): Rendered {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        lateinit var rendered: Rendered
        instrumentation.runOnMainSync {
            val context = instrumentation.targetContext
            val palette = MarkdownPalette(
                accent = Color(0xFF5B55E7),
                codeBackground = Color(0xFF00E000),
                codeInk = Color(0xFF000000),
                preBackground = Color(0xFF0000E0),
                preInk = Color(0xFFFFFFFF),
                border = Color(0xFFFFFF00),
            )
            val style = MarkdownStyle.create(context, palette)
            val view = TextView(context).apply {
                setPadding(0, 0, 0, 0)
                setBackgroundColor(AndroidColor.TRANSPARENT)
                includeFontPadding = false
                setLineSpacing(0f, 1.5f)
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
            rendered = Rendered(view, bitmap)
        }
        return rendered
    }

    private fun greenWidth(bitmap: Bitmap, left: Float, right: Float, y: Int): Int {
        if (y < 0 || y >= bitmap.height) return 0
        val from = floor(left).toInt().coerceAtLeast(0)
        val to = ceil(right).toInt().coerceAtMost(bitmap.width - 1)
        var count = 0
        for (x in from..to) {
            if (isGreen(bitmap.getPixel(x, y))) count++
        }
        return count
    }

    private fun paintedWidth(bitmap: Bitmap, left: Float, right: Float, y: Int): Int {
        if (y < 0 || y >= bitmap.height) return 0
        val from = floor(left).toInt().coerceAtLeast(0)
        val to = ceil(right).toInt().coerceAtMost(bitmap.width - 1)
        var count = 0
        for (x in from..to) {
            if (!isMagenta(bitmap.getPixel(x, y))) count++
        }
        return count
    }

    private fun isGreen(pixel: Int): Boolean {
        val r = (pixel shr 16) and 0xFF
        val g = (pixel shr 8) and 0xFF
        val b = pixel and 0xFF
        return r < 80 && g > 150 && b < 80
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
