package app.collab.ui

import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.Typeface
import android.text.Layout
import android.text.SpannableStringBuilder
import android.text.Spanned
import android.text.StaticLayout
import android.text.TextPaint
import android.text.style.ReplacementSpan
import kotlin.math.ceil
import kotlin.math.floor

internal data class MarkdownTableCell(
    val text: Spanned,
    val alignment: Layout.Alignment,
)

/**
 * Replacement span that lays out and paints a complete GFM table.
 *
 * Markwon 4.6.2's TablePlugin hard-codes equal column widths (`cellWidth = width / n`), which
 * wastes space on short columns and squeezes long ones. This span measures each column's content
 * and unbreakable words, distributes the TextView width with water-filling, and draws the cells
 * itself. [MarkdownTextView.onMeasure] prepares the cached layouts with the real measured width
 * before StaticLayout asks [getSize], so the reserved line height always matches the table.
 */
private const val MAX_GRID_COLUMNS = 3

internal class MarkdownTableSpan(
    private val spanStart: Int,
    private val rows: List<List<MarkdownTableCell>>,
    private val headerRows: Int,
    private val gapAfter: Int,
    private val borderColor: Int,
    private val borderWidth: Float,
    private val radius: Float,
    private val cellHorizontalPadding: Int,
    private val cellVerticalPadding: Int,
    private val labelColor: Int,
    private val dividerColor: Int,
    private val minColumnWidth: Int,
    private val blockGap: Int,
    private val stackPadding: Int,
) : ReplacementSpan() {
    private data class LayoutKey(
        val width: Int,
        val textSize: Float,
        val color: Int,
        val typeface: Typeface?,
    )

    private class RowLayout(
        val top: Int,
        val height: Int,
        val cells: List<StaticLayout>,
    )

    private var layoutKey: LayoutKey? = null
    private var cachedWidth = 0
    private var columnWidths: IntArray = IntArray(0)
    private var rowLayouts: List<RowLayout> = emptyList()
    private var stacked = false
    private var stackedBlocks: List<MarkdownStackedBlock> = emptyList()
    private var tableHeight = 0
    private val borderPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val rect = RectF()

    /**
     * Builds the cell layouts for [width] before the TextView measures its paragraph lines.
     * [textColor] comes from the TextView's resolved color because `paint.color` can still hold
     * the previous draw color right after `setTextColor`.
     */
    internal fun prepare(width: Int, paint: TextPaint, textColor: Int): Boolean {
        return width > 0 && ensureLayouts(width, paint, textColor)
    }

    /** Fresh mutable span for one TextView so cached Spanned copies never share layout state. */
    internal fun copy(spanStart: Int = this.spanStart): MarkdownTableSpan = MarkdownTableSpan(
        spanStart = spanStart,
        rows = rows,
        headerRows = headerRows,
        gapAfter = gapAfter,
        borderColor = borderColor,
        borderWidth = borderWidth,
        radius = radius,
        cellHorizontalPadding = cellHorizontalPadding,
        cellVerticalPadding = cellVerticalPadding,
        labelColor = labelColor,
        dividerColor = dividerColor,
        minColumnWidth = minColumnWidth,
        blockGap = blockGap,
        stackPadding = stackPadding,
    )

    internal fun columnWidths(): IntArray = columnWidths.copyOf()

    internal fun columnLeft(column: Int): Int {
        var left = 0
        for (index in 0 until column.coerceAtMost(columnWidths.size)) left += columnWidths[index]
        return left
    }

    internal fun cardHeight(): Int = tableHeight

    internal fun gapAfterPx(): Int = gapAfter

    internal fun rowCount(): Int = rowLayouts.size

    internal fun rowTop(row: Int): Int = rowLayouts.getOrNull(row)?.top ?: 0

    internal fun rowHeight(row: Int): Int = rowLayouts.getOrNull(row)?.height ?: 0

    internal fun cellLayout(row: Int, column: Int): StaticLayout? =
        rowLayouts.getOrNull(row)?.cells?.getOrNull(column)

    internal fun cellText(row: Int, column: Int): Spanned? =
        rows.getOrNull(row)?.getOrNull(column)?.text

    internal fun isStacked(): Boolean = stacked

    internal fun stackedBlockCount(): Int = stackedBlocks.size

    internal fun stackedBlockTop(index: Int): Int = stackedBlocks.getOrNull(index)?.top ?: 0

    internal fun stackedBlockHeight(index: Int): Int = stackedBlocks.getOrNull(index)?.height ?: 0

    internal fun stackedBlockLayout(index: Int): StaticLayout? =
        stackedBlocks.getOrNull(index)?.layout

    override fun getSize(
        paint: Paint,
        text: CharSequence,
        start: Int,
        end: Int,
        fm: Paint.FontMetricsInt?,
    ): Int {
        // A ReplacementSpan covering newlines is measured once per paragraph line. Only the first
        // table line carries the card height; the remaining text rows collapse to zero height.
        if (start != spanStart) {
            fm?.let {
                it.ascent = 0
                it.top = 0
                it.descent = 0
                it.bottom = 0
            }
            return 0
        }
        val width = cachedWidth
        if (width <= 0) {
            fm?.let {
                it.ascent = 0
                it.top = 0
                it.descent = 0
                it.bottom = 0
            }
            return 0
        }
        val multiplier = lineMultiplier(text, end)
        fm?.let { applyRowHeight(it, tableHeight + gapAfter, multiplier) }
        return width
    }

    override fun draw(
        canvas: Canvas,
        text: CharSequence,
        start: Int,
        end: Int,
        x: Float,
        top: Int,
        y: Int,
        bottom: Int,
        paint: Paint,
    ) {
        if (start != spanStart) return
        val width = cachedWidth
        if (width <= 0 || tableHeight <= 0) return
        if (stacked) {
            drawStacked(canvas, x, top)
            return
        }
        if (columnWidths.isEmpty()) return

        val cardLeft = x
        val cardTop = top.toFloat()
        val cardRight = x + width
        val cardBottom = cardTop + tableHeight

        if (borderWidth > 0f) {
            val inset = borderWidth / 2f
            borderPaint.style = Paint.Style.FILL
            borderPaint.color = borderColor
            for (rowIndex in 1 until rowLayouts.size) {
                val lineY = cardTop + rowLayouts[rowIndex].top
                canvas.drawRect(
                    cardLeft + inset,
                    lineY - inset,
                    cardRight - inset,
                    lineY + inset,
                    borderPaint,
                )
            }
            borderPaint.style = Paint.Style.STROKE
            borderPaint.strokeWidth = borderWidth
            rect.set(cardLeft + inset, cardTop + inset, cardRight - inset, cardBottom - inset)
            val strokeRadius = (radius - inset).coerceAtLeast(0f)
            canvas.drawRoundRect(rect, strokeRadius, strokeRadius, borderPaint)
        }

        for (rowIndex in rowLayouts.indices) {
            val rowLayout = rowLayouts[rowIndex]
            var xOffset = 0
            for (column in rowLayout.cells.indices) {
                val cellLayout = rowLayout.cells[column]
                canvas.save()
                canvas.translate(
                    cardLeft + xOffset + cellHorizontalPadding,
                    cardTop + rowLayout.top + cellVerticalPadding,
                )
                cellLayout.draw(canvas)
                canvas.restore()
                xOffset += columnWidths[column]
            }
        }
    }

    private fun drawStacked(canvas: Canvas, x: Float, top: Int) {
        drawStackedTable(
            canvas = canvas,
            x = x,
            top = top,
            width = cachedWidth,
            height = tableHeight,
            blocks = stackedBlocks,
            borderColor = borderColor,
            borderWidth = borderWidth,
            radius = radius,
            dividerColor = dividerColor,
            blockGap = blockGap,
            stackPadding = stackPadding,
            paint = borderPaint,
            rect = rect,
        )
    }

    private fun lineMultiplier(text: CharSequence, end: Int): Float =
        if (end >= text.length) 1f else MARKDOWN_LINE_SPACING_MULTIPLIER

    private fun applyRowHeight(fm: Paint.FontMetricsInt, totalHeight: Int, multiplier: Float) {
        // StaticLayout scales non-final lines by the TextView line-spacing multiplier; rounding
        // up guarantees the reserved line never ends inside the card or its trailing gap.
        val rawHeight = ceil(totalHeight / multiplier).toInt().coerceAtLeast(1)
        fm.ascent = -rawHeight
        fm.top = -rawHeight
        fm.descent = 0
        fm.bottom = 0
    }

    private fun ensureLayouts(width: Int, basePaint: TextPaint, textColor: Int): Boolean {
        val key = LayoutKey(width, basePaint.textSize, textColor, basePaint.typeface)
        if (key == layoutKey) return false
        layoutKey = key
        cachedWidth = width
        buildLayouts(width, basePaint, textColor)
        return true
    }

    private fun buildLayouts(width: Int, basePaint: TextPaint, textColor: Int) {
        val columns = rows.maxOfOrNull { it.size } ?: 0
        stacked = false
        stackedBlocks = emptyList()
        if (columns == 0) {
            columnWidths = IntArray(0)
            rowLayouts = emptyList()
            tableHeight = 0
            return
        }
        val measurePaint = TextPaint(basePaint).apply { color = textColor }
        val maxWidths = FloatArray(columns)
        val minWidths = FloatArray(columns)
        for (column in 0 until columns) {
            var maxWidth = 0f
            var minWidth = 0f
            for (row in rows) {
                val cell = row.getOrNull(column) ?: continue
                val desired = Layout.getDesiredWidth(cell.text, measurePaint)
                if (desired > maxWidth) maxWidth = desired
                val segment = widestUnbreakableSegment(cell.text, measurePaint)
                if (segment > minWidth) minWidth = segment
            }
            maxWidths[column] = maxWidth
            minWidths[column] = minWidth
        }
        val candidateWidths = computeColumnWidths(
            totalWidth = width,
            maxWidths = maxWidths,
            minWidths = minWidths,
            padding = cellHorizontalPadding * 2,
        )
        val squeezed = candidateWidths.indices.any { col ->
            candidateWidths[col] < minColumnWidth && ceil(maxWidths[col] + cellHorizontalPadding * 2).toInt() > candidateWidths[col]
        }
        if (columns > MAX_GRID_COLUMNS || squeezed) {
            stacked = true
            columnWidths = IntArray(0)
            rowLayouts = emptyList()
            buildStackedLayouts(width, measurePaint, textColor)
            return
        }
        columnWidths = candidateWidths
        val layouts = ArrayList<RowLayout>(rows.size)
        var y = 0
        for (rowIndex in rows.indices) {
            val row = rows[rowIndex]
            val cells = ArrayList<StaticLayout>(columns)
            var maxHeight = 0
            for (column in 0 until columns) {
                val cell = row.getOrNull(column)
                val source = SpannableStringBuilder(cell?.text ?: "")
                if (source.isEmpty()) source.append(' ')
                val cellPaint = TextPaint(basePaint)
                cellPaint.color = textColor
                if (rowIndex < headerRows) cellPaint.isFakeBoldText = true
                val cellWidth = (columnWidths[column] - 2 * cellHorizontalPadding).coerceAtLeast(0)
                val layout = StaticLayout.Builder.obtain(source, 0, source.length, cellPaint, cellWidth)
                    .setAlignment(cell?.alignment ?: Layout.Alignment.ALIGN_NORMAL)
                    .setLineSpacing(0f, MARKDOWN_LINE_SPACING_MULTIPLIER)
                    .setIncludePad(false)
                    .build()
                cells.add(layout)
                if (layout.height > maxHeight) maxHeight = layout.height
            }
            val rowHeight = maxHeight + 2 * cellVerticalPadding
            layouts.add(RowLayout(y, rowHeight, cells))
            y += rowHeight
        }
        rowLayouts = layouts
        tableHeight = y
    }

    private fun buildStackedLayouts(width: Int, basePaint: TextPaint, textColor: Int) {
        val stackedTable = buildStackedTable(
            rows = rows,
            headerRows = headerRows,
            width = width,
            basePaint = basePaint,
            textColor = textColor,
            labelColor = labelColor,
            blockGap = blockGap,
            stackPadding = stackPadding,
        )
        stackedBlocks = stackedTable.blocks
        tableHeight = stackedTable.height
    }
    private fun widestUnbreakableSegment(text: Spanned, paint: TextPaint): Float {
        var maxWidth = 0f
        var start = -1
        fun flush(end: Int) {
            if (start >= 0 && end > start) {
                val width = Layout.getDesiredWidth(text.subSequence(start, end), paint)
                if (width > maxWidth) maxWidth = width
            }
            start = -1
        }
        for (index in 0 until text.length) {
            val char = text[index]
            if (char.isWhitespace()) {
                flush(index)
                continue
            }
            if (start < 0) {
                start = index
            } else if (isCjkIdeograph(char) || isCjkIdeograph(text[index - 1])) {
                flush(index)
                start = index
            }
        }
        flush(text.length)
        return maxWidth
    }

    private fun isCjkIdeograph(char: Char): Boolean =
        char in '\u3040'..'\u30FF' ||
            char in '\u3400'..'\u4DBF' ||
            char in '\u4E00'..'\u9FFF' ||
            char in '\uAC00'..'\uD7AF' ||
            char in '\uF900'..'\uFAFF'

    private fun computeColumnWidths(
        totalWidth: Int,
        maxWidths: FloatArray,
        minWidths: FloatArray,
        padding: Int,
    ): IntArray {
        val count = maxWidths.size
        if (count == 0) return IntArray(0)
        val maxSum = (0 until count).sumOf { maxWidths[it].toDouble() }
        val paddedMax = DoubleArray(count) { maxWidths[it].toDouble() + padding }
        val paddedMin = DoubleArray(count) { minWidths[it].toDouble() + padding }
        val baseMax = IntArray(count) { kotlin.math.ceil(paddedMax[it]).toInt() }
        val baseMaxSum = baseMax.sum()
        val widths = DoubleArray(count)
        if (baseMaxSum <= totalWidth) {
            val surplus = (totalWidth - baseMaxSum).toDouble()
            for (index in 0 until count) {
                val extra = if (maxSum > 0.0) {
                    surplus * maxWidths[index] / maxSum
                } else {
                    surplus / count
                }
                widths[index] = baseMax[index] + extra
            }
            return roundWidths(widths, totalWidth)
        }
        val paddedMinSum = paddedMin.sum()
        val capFloors = paddedMinSum <= totalWidth
        var low = 0.0
        var high = paddedMax.maxOrNull() ?: totalWidth.toDouble()
        repeat(48) {
            val mid = (low + high) / 2.0
            var sum = 0.0
            for (index in 0 until count) {
                val width = if (capFloors) {
                    mid.coerceIn(paddedMin[index], paddedMax[index])
                } else {
                    minOf(mid, paddedMax[index])
                }
                sum += width
            }
            if (sum < totalWidth) low = mid else high = mid
        }
        val cap = (low + high) / 2.0
        for (index in 0 until count) {
            widths[index] = if (capFloors) {
                cap.coerceIn(paddedMin[index], paddedMax[index])
            } else {
                minOf(cap, paddedMax[index])
            }
        }
        return roundWidths(widths, totalWidth)
    }

    private fun roundWidths(values: DoubleArray, total: Int): IntArray {
        val count = values.size
        val result = IntArray(count)
        val fractions = DoubleArray(count)
        var sum = 0
        for (index in 0 until count) {
            val value = values[index].coerceAtLeast(0.0)
            val whole = floor(value).toInt()
            result[index] = whole
            fractions[index] = value - whole
            sum += whole
        }
        val order = (0 until count)
            .sortedWith(compareByDescending<Int> { fractions[it] }.thenBy { it })
        var extra = total - sum
        var cursor = 0
        while (extra > 0 && count > 0) {
            result[order[cursor % count]]++
            extra--
            cursor++
        }
        while (extra < 0 && count > 0) {
            val widest = (0 until count).maxByOrNull { result[it] } ?: break
            if (result[widest] <= 0) break
            result[widest]--
            extra++
        }
        return result
    }
}
