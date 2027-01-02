package app.collab.ui

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color as AndroidColor
import android.text.Spanned
import android.util.TypedValue
import android.view.View
import android.view.ViewGroup
import androidx.compose.ui.graphics.Color
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

/**
 * Covers the rotation/remasure failure mode: a MarkdownTableSpan's cached geometry must not be
 * shared across TextViews, and remeasuring one TextView at a new width must rebuild StaticLayout so
 * reserved line height matches the span's drawn height and row dividers.
 */
@RunWith(AndroidJUnit4::class)
class MarkdownTableRelayoutTest {
    private val markdown = "| 参数 | 说明 |\n| --- | --- |\n" +
        "| `listen` | 监听地址与局域网端口配置说明文字 |\n" +
        "| `-dataDir` | 数据目录路径以及备份说明文字 |\n" +
        "| `relay` | 公网中继地址与回退策略说明文字 |"

    @Test
    fun tableSpansAreNotSharedBetweenTwoTextViewsOfDifferentWidths() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        lateinit var viewA: MarkdownTextView
        lateinit var viewB: MarkdownTextView
        lateinit var tableA: MarkdownTableSpan
        lateinit var tableB: MarkdownTableSpan
        InstrumentationRegistry.getInstrumentation().runOnMainSync {
            val style = style()
            val markwon = buildMarkdown(context, style)
            viewA = newView(context)
            viewB = newView(context)
            markwon.setMarkdown(viewA, markdown)
            markwon.setMarkdown(viewB, markdown)
            tableA = (viewA.text as Spanned).getSpans(0, viewA.text.length, MarkdownTableSpan::class.java).single()
            tableB = (viewB.text as Spanned).getSpans(0, viewB.text.length, MarkdownTableSpan::class.java).single()
        }
        assertTrue("beforeSetText must give each view its own table span", tableA !== tableB)

        var widthsA: List<Int> = emptyList()
        var heightA = 0
        InstrumentationRegistry.getInstrumentation().runOnMainSync {
            measureAndLayout(viewA, 1080)
            widthsA = tableA.columnWidths().toList()
            heightA = tableA.cardHeight()
            // Measuring another view at a narrower width previously overwrote shared span state.
            measureAndLayout(viewB, 620)
            assertEquals("view A column widths stay intact", widthsA, tableA.columnWidths().toList())
            assertEquals("view A card height stays intact", heightA, tableA.cardHeight())
            assertTrue(viewB.width == 620)
        }
    }

    @Test
    fun remeasureAcrossWidthsRebuildsStaticLayoutAndKeepsDividersOnRowBoundaries() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val palette = MarkdownPalette(
            accent = Color(0xFF5B55E7),
            codeInk = Color(0xFF000000),
            preInk = Color(0xFFFFFFFF),
            border = Color(0xFFFFFF00),
        )
        val style = MarkdownStyle.create(context, palette)
        lateinit var view: MarkdownTextView
        InstrumentationRegistry.getInstrumentation().runOnMainSync {
            view = newView(context)
            buildMarkdown(context, style).setMarkdown(view, markdown)
            for (width in listOf(1080, 700, 1080)) {
                measureAndLayout(view, width)
                val text = view.text as Spanned
                val table = text.getSpans(0, text.length, MarkdownTableSpan::class.java).single()
                val layout = view.layout
                val tableLine = layout.getLineForOffset(text.getSpanStart(table))
                val tableTop = layout.getLineTop(tableLine)
                val reservedHeight = layout.getLineBottom(tableLine) - tableTop
                assertTrue(
                    "width=$width reserved height=$reservedHeight matches card=${table.cardHeight()}",
                    kotlin.math.abs(reservedHeight - table.cardHeight()) <= 2,
                )
                val bitmap = Bitmap.createBitmap(view.measuredWidth, view.measuredHeight, Bitmap.Config.ARGB_8888)
                Canvas(bitmap).apply {
                    drawColor(AndroidColor.MAGENTA)
                    view.draw(this)
                }
                val probeX = (style.tableCellPadding * 0.4f).toInt().coerceAtLeast(2)
                val border = style.borderWidth
                val dividerTolerance = border + 2
                for (row in 1 until table.rowCount()) {
                    val lineY = tableTop + table.rowTop(row)
                    var yellowNear = false
                    for (dy in -dividerTolerance..dividerTolerance) {
                        if (isYellow(bitmap.getPixel(probeX, (lineY + dy).coerceIn(0, bitmap.height - 1)))) {
                            yellowNear = true
                        }
                    }
                    assertTrue("width=$width row divider row=$row drawn at $lineY", yellowNear)
                    // Half a vertical padding away from the divider stays clean background (no text overlap).
                    val cleanY = (lineY - style.tableCellVerticalPadding / 2).coerceIn(0, bitmap.height - 1)
                    assertTrue(
                        "width=$width space above divider row=$row is clean padding, pixel=${Integer.toHexString(bitmap.getPixel(probeX, cleanY))}",
                        isMagenta(bitmap.getPixel(probeX, cleanY)),
                    )
                }
            }
        }
    }

    private fun style(): MarkdownStyle = MarkdownStyle.create(
        InstrumentationRegistry.getInstrumentation().targetContext,
        MarkdownPalette(
            accent = Color(0xFF5B55E7),
            codeInk = Color(0xFF000000),
            preInk = Color(0xFFFFFFFF),
            border = Color(0xFFFFFF00),
        ),
    )

    private fun newView(context: android.content.Context): MarkdownTextView = MarkdownTextView(context).apply {
        layoutParams = ViewGroup.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT,
            ViewGroup.LayoutParams.WRAP_CONTENT,
        )
        setPadding(0, 0, 0, 0)
        setBackgroundColor(AndroidColor.TRANSPARENT)
        includeFontPadding = false
        setLineSpacing(0f, MARKDOWN_LINE_SPACING_MULTIPLIER)
        setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f)
        setTextColor(AndroidColor.WHITE)
    }

    private fun measureAndLayout(view: MarkdownTextView, width: Int) {
        val widthSpec = View.MeasureSpec.makeMeasureSpec(width, View.MeasureSpec.EXACTLY)
        val heightSpec = View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED)
        view.measure(widthSpec, heightSpec)
        view.layout(0, 0, view.measuredWidth, view.measuredHeight)
    }

    private fun isYellow(pixel: Int): Boolean {
        val r = (pixel shr 16) and 0xFF
        val g = (pixel shr 8) and 0xFF
        val b = pixel and 0xFF
        return r > 150 && g > 150 && b < 100
    }

    private fun isMagenta(pixel: Int): Boolean {
        val r = (pixel shr 16) and 0xFF
        val g = (pixel shr 8) and 0xFF
        val b = pixel and 0xFF
        return r > 200 && g < 80 && b > 200
    }
}
