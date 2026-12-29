package app.collab.ui

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color as AndroidColor
import android.graphics.Path
import android.graphics.RectF
import android.text.Layout
import android.text.Spanned
import android.text.TextPaint
import android.util.TypedValue
import android.view.View
import android.view.ViewGroup
import androidx.compose.ui.graphics.Color
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import kotlin.math.ceil
import kotlin.math.floor
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

/**
 * Pixel + layout coverage for the custom table: content-aware column widths, 10dp cell padding
 * without split inline-code text, a transparent surface without header band or stripes, minimal
 * horizontal hairlines plus a rounded 1dp border, transparent inline-code padding in cells, and
 * the trailing paragraph gap.
 */
@RunWith(AndroidJUnit4::class)
class MarkdownTableStyleIntegrationTest {
    private class Rendered(val view: MarkdownTextView, val bitmap: Bitmap, val style: MarkdownStyle)

    @Test
    fun t2ColumnWidthsPrioritizeTheDescriptionColumn() {
        val markdown = "| 项目 | 状态 | 说明 |\n| --- | --- | --- |\n" +
            "| craft | 已注册 | Capacitor 应用，根目录在 ~/Work/craft |\n" +
            "| collab | 未注册 | Go Node + Android 客户端，说明文字比较长会换行的那种 |\n" +
            "| `nodeId` | 正常 | 短 |"
        val rendered = render(markdown, 15f)
        val text = rendered.view.text as Spanned
        val layout = requireNotNull(rendered.view.layout)
        val table = text.getSpans(0, text.length, MarkdownTableSpan::class.java).single()
        val widths = table.columnWidths()
        assertEquals("T2 must have three columns", 3, widths.size)
        assertEquals("columns must fill the available width", layout.width, widths.sum())
        val project = widths[0]
        val status = widths[1]
        val desc = widths[2]
        assertTrue(
            "说明 must be wider than 项目 and 状态: widths=${widths.toList()}",
            desc > project && desc > status,
        )
        assertTrue(
            "说明 must get at least 45% of the width: desc=$desc width=${layout.width}",
            desc >= layout.width * 0.45f,
        )
        val padding = rendered.style.tableCellPadding
        val paint = TextPaint(rendered.view.paint)
        for (column in 0..1) {
            var maxWidth = 0f
            for (row in 0 until table.rowCount()) {
                val cellText = requireNotNull(table.cellText(row, column))
                val desired = Layout.getDesiredWidth(cellText, paint)
                if (desired > maxWidth) maxWidth = desired
                assertEquals(
                    "column $column row $row must not wrap",
                    1,
                    requireNotNull(table.cellLayout(row, column)).lineCount,
                )
            }
            assertTrue(
                "column $column width ${widths[column]} must cover maxW=$maxWidth + 2p",
                widths[column] >= ceil(maxWidth + 2 * padding).toInt(),
            )
        }
        val descriptionCell = requireNotNull(table.cellLayout(1, 2))
        assertEquals(widths[2] - 2 * padding, descriptionCell.width)
    }

    @Test
    fun t3InlineCodeCellsStaySingleLineAt10dpPadding() {
        val markdown = "| 字段 | 类型 | 必填 | 默认值 |\n| --- | --- | --- | --- |\n" +
            "| requestId | string | 是 | — |\n" +
            "| effort | string | 否 | max |\n" +
            "| `profileId` | string | 是 | — |"
        val rendered = render(markdown, 15f)
        val text = rendered.view.text as Spanned
        val layout = requireNotNull(rendered.view.layout)
        val table = text.getSpans(0, text.length, MarkdownTableSpan::class.java).single()
        val density = InstrumentationRegistry.getInstrumentation()
            .targetContext.resources.displayMetrics.density
        assertEquals((10f * density).toInt(), rendered.style.tableCellPadding)
        assertEquals("T3 must have four columns", 4, table.columnWidths().size)
        assertEquals("columns must fill the available width", layout.width, table.columnWidths().sum())
        val requestCell = requireNotNull(table.cellLayout(1, 0))
        val profileCell = requireNotNull(table.cellLayout(3, 0))
        assertEquals("requestId must stay on one line", 1, requestCell.lineCount)
        assertEquals("profileId must stay on one line", 1, profileCell.lineCount)
        assertEquals("profileId", profileCell.text.toString())
    }

    @Test
    fun tableHasTransparentSurfaceHorizontalHairlinesAndRoundedBorder() {
        val rendered = render("| a | b |\n| --- | --- |\n| c | d |\n| e | f |", 15f)
        val text = rendered.view.text as Spanned
        val layout = requireNotNull(rendered.view.layout)
        val bitmap = rendered.bitmap
        val table = text.getSpans(0, text.length, MarkdownTableSpan::class.java).single()
        val tableLine = layout.getLineForOffset(text.getSpanStart(table))
        val tableTop = layout.getLineTop(tableLine)
        val width = layout.width
        val padV = rendered.style.tableCellVerticalPadding
        val border = rendered.style.borderWidth
        val row0Top = tableTop + table.rowTop(0)
        val row1Top = tableTop + table.rowTop(1)
        val row2Top = tableTop + table.rowTop(2)
        val xCell = width / 4

        assertTrue(
            "header band must be transparent (no tint)",
            isMagenta(bitmap.getPixel(xCell, row0Top + padV / 2)),
        )
        assertTrue(
            "first body row must be transparent",
            isMagenta(bitmap.getPixel(xCell, row1Top + padV / 2)),
        )
        assertTrue(
            "second body row must be transparent (no stripes)",
            isMagenta(bitmap.getPixel(xCell, row2Top + padV / 2)),
        )
        assertEquals(
            "body rows must have identical backgrounds",
            bitmap.getPixel(xCell, row1Top + padV / 2),
            bitmap.getPixel(xCell, row2Top + padV / 2),
        )

        val bodyScanY = row1Top + table.rowHeight(1) / 2
        var verticalBorderPixels = 0
        for (x in border.toInt() until (width - border.toInt())) {
            if (isYellow(bitmap.getPixel(x, bodyScanY))) verticalBorderPixels++
        }
        assertEquals("no vertical grid inside a body row", 0, verticalBorderPixels)
        assertTrue(
            "column boundary must stay transparent",
            isMagenta(bitmap.getPixel(table.columnLeft(1), row1Top + padV + 4)),
        )

        assertTrue(
            "row separator hairline must render",
            isYellow(bitmap.getPixel(xCell, row1Top)),
        )
        val leftBorderX = (border / 2).toInt().coerceAtLeast(0)
        val midCardY = tableTop + table.cardHeight() / 2
        assertTrue(
            "outer border must render in the border color",
            isYellow(bitmap.getPixel(leftBorderX, midCardY)),
        )
        assertTrue(
            "table corners must be rounded and transparent",
            isMagenta(bitmap.getPixel(1, tableTop + 1)),
        )
    }

    @Test
    fun inlineCodePaddingIsTransparentInTableCell() {
        val rendered = render("| a | b |\n| --- | --- |\n| `code` | d |", 15f)
        val text = rendered.view.text as Spanned
        val layout = requireNotNull(rendered.view.layout)
        val bitmap = rendered.bitmap
        val table = text.getSpans(0, text.length, MarkdownTableSpan::class.java).single()
        val cellLayout = requireNotNull(table.cellLayout(1, 0))
        val cellText = cellLayout.text as Spanned
        val codeSpan = cellText.getSpans(
            0,
            cellText.length,
            MarkdownInlineCodeSpan::class.java,
        ).single()
        val tableLine = layout.getLineForOffset(text.getSpanStart(table))
        val originX = table.columnLeft(0) + rendered.style.tableCellPadding
        val originY = layout.getLineTop(tableLine) + table.rowTop(1) +
            rendered.style.tableCellVerticalPadding
        val selection = RectF()
        val selectionPath = Path()
        cellLayout.getSelectionPath(
            cellText.getSpanStart(codeSpan),
            cellText.getSpanEnd(codeSpan),
            selectionPath,
        )
        selectionPath.computeBounds(selection, true)
        val inner = rendered.style.inlineHorizontalPadding.toFloat()
        val outer = rendered.style.inlineOuterGap.toFloat()
        val boxLeft = originX + selection.left
        val boxRight = originX + selection.right
        val midY = originY + (cellLayout.getLineTop(0) + cellLayout.getLineBottom(0)) / 2
        assertTrue(
            "inline-code left inner padding must stay transparent in cells",
            isMagenta(bitmap.getPixel((boxLeft + outer + inner / 2f).toInt(), midY)),
        )
        assertTrue(
            "inline-code right inner padding must stay transparent in cells",
            isMagenta(bitmap.getPixel((boxRight - outer - inner / 2f).toInt(), midY)),
        )
        assertTrue(
            "inline-code outer gap must stay transparent in cells",
            isMagenta(bitmap.getPixel((boxLeft + outer / 2f).toInt(), midY)),
        )
        var inkFound = false
        val xStart = ceil(boxLeft + outer + inner).toInt().coerceAtLeast(0)
        val xEnd = floor(boxRight - outer - inner).toInt().coerceAtMost(bitmap.width - 1)
        val yStart = (originY + cellLayout.getLineTop(0)).coerceAtLeast(0)
        val yEnd = (originY + cellLayout.getLineBottom(0)).coerceAtMost(bitmap.height - 1)
        for (y in yStart..yEnd) {
            for (x in xStart..xEnd) {
                if (isInk(bitmap.getPixel(x, y))) {
                    inkFound = true
                    break
                }
            }
            if (inkFound) break
        }
        assertTrue("table cell code glyphs must render", inkFound)
    }

    @Test
    fun t1GapAfterTableMatchesParagraphSpacingAndIsAbsentForFinalTable() {
        val withAfter = render(
            "| 参数 | 说明 |\n| --- | --- |\n| `listen` | 监听地址 |\n" +
                "| `-dataDir` | 数据目录 |\n\n表格后面的一段文字。",
            15f,
        )
        val afterText = withAfter.view.text as Spanned
        val afterLayout = requireNotNull(withAfter.view.layout)
        val afterTable = afterText.getSpans(0, afterText.length, MarkdownTableSpan::class.java).single()
        val tableLine = afterLayout.getLineForOffset(afterText.getSpanStart(afterTable))
        val tableTop = afterLayout.getLineTop(tableLine)
        val paragraphLine = afterLayout.getLineForOffset(afterText.getSpanEnd(afterTable))
        val gap = afterLayout.getLineTop(paragraphLine) - (tableTop + afterTable.cardHeight())
        val expected = withAfter.style.paragraphSpacing
        assertTrue(
            "gap between card bottom and paragraph line top must be ~${expected}px: $gap",
            gap in (expected - 3)..(expected + 3),
        )
        assertTrue("paragraph must start on a later line", paragraphLine > tableLine)

        val finalTable = render(
            "| 参数 | 说明 |\n| --- | --- |\n| `listen` | 监听地址 |\n| `-dataDir` | 数据目录 |",
            15f,
        )
        val finalText = finalTable.view.text as Spanned
        val finalLayout = requireNotNull(finalTable.view.layout)
        val span = finalText.getSpans(0, finalText.length, MarkdownTableSpan::class.java).single()
        val finalHeight = finalLayout.getLineBottom(finalLayout.lineCount - 1) -
            finalLayout.getLineTop(0)
        assertTrue(
            "final table must not add a trailing gap: height=$finalHeight card=${span.cardHeight()}",
            finalHeight in (span.cardHeight() - 2)..(span.cardHeight() + 2),
        )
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
