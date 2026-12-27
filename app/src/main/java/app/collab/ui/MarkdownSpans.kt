package app.collab.ui

import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Path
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
import kotlin.math.min

internal data class MarkdownSpanRange<T>(
    val span: T,
    val start: Int,
    val end: Int,
)

/**
 * Vertical bounds for an inline-code background box. The box is anchored to the shared text
 * baseline and uses the code font's own ascent/descent plus equal padding, so it stays centered
 * at every text size instead of relying on a fixed offset.
 */
internal fun inlineCodeVerticalBounds(
    baseline: Float,
    ascent: Float,
    descent: Float,
    verticalPadding: Float,
): ClosedFloatingPointRange<Float> {
    val top = baseline + ascent - verticalPadding
    val bottom = baseline + descent + verticalPadding
    return top..bottom
}

/** Inline code keeps its real text for selection/copy; the rounded box is painted separately. */
internal class MarkdownInlineCodeSpan(
    private val textColor: Int,
    val backgroundColor: Int,
    val horizontalPadding: Float,
    val verticalPadding: Float,
    private val textSizeRatio: Float,
) : MetricAffectingSpan() {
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
    private val topSpacing: Int = 0,
    private val bottomSpacing: Int = 0,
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
 * One [LineBackgroundSpan] over the whole TextView paints code surfaces in layout coordinates.
 * Keeping the drawing here means inline code and code blocks keep real selectable text and can
 * wrap normally instead of using atomic replacement spans.
 */
internal class MarkdownBackgroundSpan(
    private val viewRef: WeakReference<TextView>,
    private val inlineRuns: List<MarkdownSpanRange<MarkdownInlineCodeSpan>>,
    private val blockRuns: List<MarkdownSpanRange<MarkdownCodeBlockSpan>>,
    private val inlineRadius: Float,
    private val blockRadius: Float,
    private val blockBackgroundColor: Int,
    private val blockBorderColor: Int,
    private val blockBorderWidth: Float,
) : LineBackgroundSpan {
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val rect = RectF()
    private val path = Path()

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
        if (inlineRuns.isEmpty() && blockRuns.isEmpty()) return
        val layout = viewRef.get()?.layout ?: return
        drawCodeBlocks(canvas, layout, start, end)
        drawInlineCode(canvas, layout, text, start, end, baseline)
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
            if (boxRight <= boxLeft) continue
            paint.style = Paint.Style.FILL
            paint.color = blockBackgroundColor
            canvas.drawRoundRect(boxLeft, boxTop, boxRight, boxBottom, blockRadius, blockRadius, paint)
            if (blockBorderWidth > 0f) {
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

    @Suppress("DEPRECATION")
    private fun drawInlineCode(
        canvas: Canvas,
        layout: Layout,
        text: CharSequence,
        lineStart: Int,
        lineEnd: Int,
        baseline: Int,
    ) {
        for (run in inlineRuns) {
            if (run.start >= lineEnd || run.end <= lineStart) continue
            val segmentStart = max(run.start, lineStart)
            val rawEnd = min(run.end, lineEnd)
            val segmentEnd = if (rawEnd > segmentStart && text[rawEnd - 1] == '\n') rawEnd - 1 else rawEnd
            if (segmentEnd <= segmentStart) continue
            val span = run.span
            if (span.ascent == 0f && span.descent == 0f) continue
            path.reset()
            layout.getSelectionPath(segmentStart, segmentEnd, path)
            path.computeBounds(rect, true)
            if (rect.right <= rect.left) continue
            val bounds = inlineCodeVerticalBounds(
                baseline = baseline.toFloat(),
                ascent = span.ascent,
                descent = span.descent,
                verticalPadding = span.verticalPadding,
            )
            val boxLeft = (rect.left - span.horizontalPadding).coerceAtLeast(0f)
            val boxRight = (rect.right + span.horizontalPadding)
                .coerceAtMost(layout.width.toFloat())
            if (boxRight <= boxLeft) continue
            paint.style = Paint.Style.FILL
            paint.color = span.backgroundColor
            canvas.drawRoundRect(
                boxLeft,
                bounds.start,
                boxRight,
                bounds.endInclusive,
                inlineRadius,
                inlineRadius,
                paint,
            )
        }
    }
}
