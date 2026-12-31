package app.collab.ui

import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.RectF
import android.text.SpannableStringBuilder
import android.text.Spanned
import android.text.StaticLayout
import android.text.TextPaint
import android.text.style.ForegroundColorSpan
import android.text.style.RelativeSizeSpan
import android.text.style.TypefaceSpan

internal const val MARKDOWN_STACKED_LABEL_SIZE_RATIO = 0.92f

internal class MarkdownStackedBlock(
    val top: Int,
    val height: Int,
    val layout: StaticLayout,
)

internal class MarkdownStackedTable(
    val blocks: List<MarkdownStackedBlock>,
    val height: Int,
)

internal fun buildStackedTable(
    rows: List<List<MarkdownTableCell>>,
    headerRows: Int,
    width: Int,
    basePaint: TextPaint,
    textColor: Int,
    labelColor: Int,
    blockGap: Int,
    stackPadding: Int,
): MarkdownStackedTable {
    val labels = if (headerRows in 1 until rows.size) rows[headerRows - 1] else null
    val body = if (labels != null) rows.subList(headerRows, rows.size) else rows
    val valuePaint = TextPaint(basePaint).apply { color = textColor }
    val innerWidth = (width - 2 * stackPadding).coerceAtLeast(1)
    val blocks = ArrayList<MarkdownStackedBlock>(body.size)
    var y = stackPadding
    for ((index, row) in body.withIndex()) {
        val source = SpannableStringBuilder()
        val columns = maxOf(row.size, labels?.size ?: 0)
        for (column in 0 until columns) {
            val cell = row.getOrNull(column) ?: continue
            if (source.isNotEmpty()) source.append('\n')
            val label = labels?.getOrNull(column)?.text
            if (label != null && label.isNotEmpty()) {
                val start = source.length
                source.append(label)
                source.setSpan(ForegroundColorSpan(labelColor), start, source.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
                source.setSpan(
                    RelativeSizeSpan(MARKDOWN_STACKED_LABEL_SIZE_RATIO),
                    start,
                    source.length,
                    Spanned.SPAN_EXCLUSIVE_EXCLUSIVE,
                )
                source.setSpan(TypefaceSpan(MARKDOWN_MEDIUM_FAMILY), start, source.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
                source.append(": ")
            }
            val start = source.length
            source.append(cell.text)
            if (source.length > start) {
                source.setSpan(
                    ForegroundColorSpan(textColor),
                    start,
                    source.length,
                    Spanned.SPAN_EXCLUSIVE_EXCLUSIVE,
                )
            }
        }
        prepareInlineCodeSpans(source, innerWidth)
        val layout = StaticLayout.Builder.obtain(source, 0, source.length, valuePaint, innerWidth)
            .setLineSpacing(0f, MARKDOWN_LINE_SPACING_MULTIPLIER)
            .setIncludePad(false)
            .build()
        blocks.add(MarkdownStackedBlock(y, layout.height, layout))
        y += layout.height
        if (index < body.size - 1) y += blockGap
    }
    return MarkdownStackedTable(blocks, y + stackPadding)
}

internal fun drawStackedTable(
    canvas: Canvas,
    x: Float,
    top: Int,
    width: Int,
    height: Int,
    blocks: List<MarkdownStackedBlock>,
    borderColor: Int,
    borderWidth: Float,
    radius: Float,
    dividerColor: Int,
    blockGap: Int,
    stackPadding: Int,
    paint: Paint,
    rect: RectF,
) {
    val cardTop = top.toFloat()
    if (borderWidth > 0f) {
        val innerLeft = x + stackPadding
        val innerRight = x + width - stackPadding
        paint.style = Paint.Style.FILL
        paint.color = dividerColor
        val thickness = borderWidth.coerceAtLeast(1f)
        for (index in 0 until blocks.size - 1) {
            val block = blocks[index]
            val lineY = cardTop + block.top + block.height + blockGap / 2f
            canvas.drawRect(innerLeft, lineY - thickness / 2f, innerRight, lineY + thickness / 2f, paint)
        }
        paint.style = Paint.Style.STROKE
        paint.strokeWidth = borderWidth
        paint.color = borderColor
        val inset = borderWidth / 2f
        rect.set(x + inset, cardTop + inset, x + width - inset, cardTop + height - inset)
        val strokeRadius = (radius - inset).coerceAtLeast(0f)
        canvas.drawRoundRect(rect, strokeRadius, strokeRadius, paint)
    }
    val innerLeft = x + stackPadding
    for (block in blocks) {
        canvas.save()
        canvas.translate(innerLeft, cardTop + block.top.toFloat())
        block.layout.draw(canvas)
        canvas.restore()
    }
}
