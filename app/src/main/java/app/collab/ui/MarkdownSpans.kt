package app.collab.ui

import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.Typeface
import android.text.Layout
import android.text.Spanned
import android.text.TextPaint
import android.text.style.LeadingMarginSpan
import android.text.style.LineBackgroundSpan
import android.text.style.LineHeightSpan
import android.text.style.MetricAffectingSpan
import android.widget.TextView
import java.lang.ref.WeakReference
import kotlin.math.max

internal data class MarkdownSpanRange<T>(
    val span: T,
    val start: Int,
    val end: Int,
)

internal const val MARKDOWN_MEDIUM_FAMILY = "sans-serif-medium"

/**
 * Inline code is plain text with the body size and medium weight, no background and no painted
 * padding. MetricAffectingSpan keeps it stateless so cached Spanned instances can be shared and
 * StaticLayout wraps long tokens natively at line and character boundaries.
 */
internal class MarkdownInlineCodeTextSpan(private val textColor: Int) : MetricAffectingSpan() {
    override fun updateMeasureState(paint: TextPaint) {
        apply(paint)
    }

    override fun updateDrawState(drawState: TextPaint) {
        apply(drawState)
    }

    private fun apply(paint: TextPaint) {
        paint.typeface = Typeface.create(MARKDOWN_MEDIUM_FAMILY, Typeface.NORMAL)
        paint.color = textColor
    }
}

/**
 * Fenced/indented code participates in line layout for the leading inset and first/last line
 * padding; its rounded surface and border are painted behind the text in one piece.
 */
internal class MarkdownCodeBlockSpan(
    private val textColor: Int,
    val horizontalPadding: Int,
    val verticalPadding: Int,
    private val textSizeRatio: Float,
) : MetricAffectingSpan(), LeadingMarginSpan, LineHeightSpan {
    var ascent: Float = 0f
        private set
    var descent: Float = 0f
        private set

    override fun updateMeasureState(paint: TextPaint) {
        apply(paint)
        ascent = paint.ascent()
        descent = paint.descent()
    }

    override fun updateDrawState(paint: TextPaint) {
        apply(paint)
        ascent = paint.ascent()
        descent = paint.descent()
    }

    private fun apply(paint: TextPaint) {
        paint.typeface = Typeface.MONOSPACE
        paint.textSize = paint.textSize * textSizeRatio
        paint.color = textColor
        paint.bgColor = 0
    }

    override fun getLeadingMargin(firstLine: Boolean): Int = horizontalPadding

    override fun drawLeadingMargin(
        canvas: Canvas,
        paint: Paint,
        x: Int,
        dir: Int,
        top: Int,
        baseline: Int,
        bottom: Int,
        text: CharSequence,
        start: Int,
        end: Int,
        first: Boolean,
        layout: Layout,
    ) = Unit

    override fun chooseHeight(
        text: CharSequence,
        start: Int,
        end: Int,
        spanstartv: Int,
        lineHeight: Int,
        fm: Paint.FontMetricsInt,
    ) {
        val spanned = text as? Spanned ?: return
        val spanStart = spanned.getSpanStart(this)
        val spanEnd = spanned.getSpanEnd(this)
        if (spanStart < 0 || spanEnd <= spanStart) return
        if (spanStart in start until end) {
            fm.ascent -= verticalPadding
            fm.top -= verticalPadding
        }
        if (spanEnd > start && spanEnd <= end) {
            fm.descent += verticalPadding
            fm.bottom += verticalPadding
        }
    }
}

/** Adds breathing room after a block without inserting empty lines into the rendered text. */
internal class MarkdownSpacingSpan(
    val topSpacing: Int = 0,
    val bottomSpacing: Int = 0,
) : LineHeightSpan {
    override fun chooseHeight(
        text: CharSequence,
        start: Int,
        end: Int,
        spanstartv: Int,
        lineHeight: Int,
        fm: Paint.FontMetricsInt,
    ) {
        val spanned = text as? Spanned ?: return
        val spanStart = spanned.getSpanStart(this)
        val spanEnd = spanned.getSpanEnd(this)
        if (spanStart < 0 || spanEnd < 0) return
        if (topSpacing > 0 && spanStart in start until end) {
            fm.ascent -= topSpacing
            fm.top -= topSpacing
        }
        if (bottomSpacing > 0 && spanEnd > start && spanEnd <= end) {
            fm.descent += bottomSpacing
            fm.bottom += bottomSpacing
        }
    }
}

/**
 * One [LineBackgroundSpan] over the whole TextView paints the 1dp rounded border of
 * fenced/indented code blocks in layout coordinates. The code surface itself is transparent.
 */
internal class MarkdownBackgroundSpan(
    private val viewRef: WeakReference<TextView>,
    private val blockRuns: List<MarkdownSpanRange<MarkdownCodeBlockSpan>>,
    private val blockRadius: Float,
    private val blockBorderColor: Int,
    private val blockBorderWidth: Float,
) : LineBackgroundSpan {
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val rect = RectF()

    override fun drawBackground(
        canvas: Canvas,
        p: Paint,
        left: Int,
        right: Int,
        top: Int,
        baseline: Int,
        bottom: Int,
        text: CharSequence,
        start: Int,
        end: Int,
        lnum: Int,
    ) {
        if (blockRuns.isEmpty()) return
        val layout = viewRef.get()?.layout ?: return
        drawCodeBlocks(canvas, layout, start, end)
    }

    private fun drawCodeBlocks(canvas: Canvas, layout: Layout, lineStart: Int, lineEnd: Int) {
        for (run in blockRuns) {
            if (run.start >= lineEnd || run.end <= lineStart) continue
            val span = run.span
            if (span.ascent == 0f && span.descent == 0f) continue
            val firstLine = layout.getLineForOffset(run.start)
            val lastLine = layout.getLineForOffset(max(run.start, run.end - 1))
            val firstBaseline = layout.getLineBaseline(firstLine).toFloat()
            val lastBaseline = layout.getLineBaseline(lastLine).toFloat()
            val boxTop = firstBaseline + span.ascent - span.verticalPadding
            val boxBottom = lastBaseline + span.descent + span.verticalPadding
            if (boxBottom <= boxTop) continue
            val textLeft = layout.getPrimaryHorizontal(layout.getLineStart(firstLine))
            val boxLeft = (textLeft - span.horizontalPadding).coerceAtLeast(0f)
            val boxRight = layout.width.toFloat()
            if (boxRight <= boxLeft || blockBorderWidth <= 0f) continue
            paint.style = Paint.Style.STROKE
            paint.strokeWidth = blockBorderWidth
            paint.color = blockBorderColor
            val inset = blockBorderWidth / 2f
            rect.set(boxLeft + inset, boxTop + inset, boxRight - inset, boxBottom - inset)
            val strokeRadius = (blockRadius - inset).coerceAtLeast(0f)
            canvas.drawRoundRect(rect, strokeRadius, strokeRadius, paint)
        }
    }
}
