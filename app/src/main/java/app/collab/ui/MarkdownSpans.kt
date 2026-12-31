package app.collab.ui

import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.Typeface
import android.text.Layout
import android.text.Spanned
import android.text.StaticLayout
import android.text.TextPaint
import android.text.style.LeadingMarginSpan
import android.text.style.LineBackgroundSpan
import android.text.style.LineHeightSpan
import android.text.style.MetricAffectingSpan
import android.text.style.ReplacementSpan
import android.widget.TextView
import java.lang.ref.WeakReference
import kotlin.math.ceil
import kotlin.math.max

internal data class MarkdownSpanRange<T>(
    val span: T,
    val start: Int,
    val end: Int,
)

internal const val MARKDOWN_MEDIUM_FAMILY = "sans-serif-medium"

internal fun markdownBodyMediumTypeface(): Typeface =
    Typeface.create(MARKDOWN_MEDIUM_FAMILY, Typeface.NORMAL)

internal fun prepareInlineCodeSpans(text: CharSequence, availableWidth: Int) {
    val spanned = text as? Spanned ?: return
    if (availableWidth <= 0) return
    for (span in spanned.getSpans(0, spanned.length, MarkdownInlineCodeSpan::class.java)) {
        span.prepare(availableWidth)
    }
}

/**
 * Whole-token replacement span for inline code. Keeping the token a single replacement unit
 * prevents the line breaker from splitting it at hyphens, span edges or between characters, while
 * the text keeps its real characters (spaces are turned into NBSP by the visitor) for copy and
 * selection. The body typeface and 2dp horizontal padding are painted here with no background;
 * an over-wide token decomposes into an internal wrapped layout as a last resort.
 */
internal class MarkdownInlineCodeSpan(
    private val textColor: Int,
    private val horizontalPadding: Float,
) : ReplacementSpan() {
    internal val typeface: Typeface = markdownBodyMediumTypeface()
    private var maxWidth = Int.MAX_VALUE
    private var wrappedLayout: StaticLayout? = null
    private var wrappedHeight = 0
    private var wrappedInnerWidth = 0

    fun prepare(availableWidth: Int) {
        maxWidth = availableWidth
    }

    private fun styledPaint(paint: Paint): TextPaint =
        TextPaint(paint).apply {
            typeface = this@MarkdownInlineCodeSpan.typeface
            color = textColor
            bgColor = 0
        }

    private fun wrapLayout(
        paint: TextPaint,
        text: CharSequence,
        start: Int,
        end: Int,
    ): StaticLayout {
        val innerWidth = (maxWidth - 2f * horizontalPadding).toInt().coerceAtLeast(1)
        val key = innerWidth * 31 + paint.textSize.toInt()
        val cached = wrappedLayout
        if (cached != null && wrappedInnerWidth == key) return cached
        val token = text.subSequence(start, end).toString()
        val layout = StaticLayout.Builder.obtain(token, 0, token.length, paint, innerWidth)
            .setIncludePad(false)
            .setLineSpacing(0f, 1f)
            .build()
        wrappedLayout = layout
        wrappedInnerWidth = key
        wrappedHeight = layout.height
        return layout
    }

    override fun getSize(
        paint: Paint,
        text: CharSequence,
        start: Int,
        end: Int,
        fm: Paint.FontMetricsInt?,
    ): Int {
        val styled = styledPaint(paint)
        val total = ceil(styled.measureText(text, start, end) + 2f * horizontalPadding).toInt()
        if (maxWidth > 0 && total > maxWidth) {
            wrapLayout(styled, text, start, end)
            fm?.let {
                it.ascent = -wrappedHeight
                it.top = -wrappedHeight
                it.descent = 0
                it.bottom = 0
            }
            return maxWidth
        }
        wrappedLayout = null
        wrappedHeight = 0
        fm?.let { styled.getFontMetricsInt(it) }
        return total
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
        val styled = styledPaint(paint)
        val layout = wrappedLayout
        if (layout != null && maxWidth > 0) {
            canvas.save()
            canvas.translate(x + horizontalPadding, top.toFloat())
            layout.draw(canvas)
            canvas.restore()
            return
        }
        canvas.drawText(text, start, end, x + horizontalPadding, y.toFloat(), styled)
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
