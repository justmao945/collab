package app.collab.ui

import android.content.Context
import android.graphics.Color as AndroidColor
import android.text.Spanned
import android.text.method.LinkMovementMethod
import android.util.TypedValue
import android.view.ViewGroup
import android.widget.TextView
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.TextUnit
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView

/**
 * TextView that resolves every table's cell layouts against the real measured content width
 * before StaticLayout builds the paragraph, so the table height reserved in [getSize] is exact.
 */
internal class MarkdownTextView(context: Context) : TextView(context) {
    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val width = MeasureSpec.getSize(widthMeasureSpec) - paddingLeft - paddingRight
        val spanned = text as? Spanned
        if (width > 0 && spanned != null) {
            prepareInlineCodeSpans(spanned, width)
            for (table in spanned.getSpans(0, spanned.length, MarkdownTableSpan::class.java)) {
                table.prepare(width, paint, currentTextColor)
            }
        }
        super.onMeasure(widthMeasureSpec, heightMeasureSpec)
    }
}

private data class MarkdownRenderKey(
    val markdown: String,
    val color: Int,
    val fontSize: Float,
    val themeKey: List<Int>,
)

/**
 * Native Markwon rendering inside a TextView. No WebView and no HTML shell are involved.
 * Theme colors, block spacing, bullet tone and line height follow the active light/dark palette.
 *
 * The TextView is natively selectable/copyable. `setTextIsSelectable` must be applied before the
 * movement method because it installs the arrow-key method, which would drop link taps; keeping
 * `LinkMovementMethod` after it preserves both link clicks and long-press selection/copy.
 */
@Composable
fun MarkdownText(
    markdown: String,
    modifier: Modifier = Modifier,
    color: Color = Color.Unspecified,
    fontSize: TextUnit = 15.sp,
) {
    val context = LocalContext.current
    val scheme = MaterialTheme.colorScheme
    val resolvedColor = if (color == Color.Unspecified) scheme.onSurface else color
    val palette = MarkdownPalette(
        accent = scheme.primary,
        codeInk = scheme.onSurface,
        preInk = scheme.onSurface,
        border = scheme.outline,
        label = scheme.onSurfaceVariant,
        divider = scheme.outlineVariant,
    )
    val style = remember(context, palette) {
        MarkdownStyle.create(context, palette)
    }
    val markwon = remember(context, style) {
        buildMarkdown(context, style)
    }
    val renderKey = MarkdownRenderKey(
        markdown = markdown,
        color = resolvedColor.toArgb(),
        fontSize = fontSize.value,
        themeKey = listOf(
            palette.accent.toArgb(),
            palette.codeInk.toArgb(),
            palette.preInk.toArgb(),
            palette.border.toArgb(),
            palette.label.toArgb(),
            palette.divider.toArgb(),
        ),
    )
    AndroidView(
        modifier = modifier.testTag("markdown_text"),
        factory = { ctx ->
            MarkdownTextView(ctx).apply {
                layoutParams = ViewGroup.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                )
                setPadding(0, 0, 0, 0)
                setBackgroundColor(AndroidColor.TRANSPARENT)
                setTextIsSelectable(true)
                movementMethod = LinkMovementMethod.getInstance()
                linksClickable = true
                includeFontPadding = false
                setLineSpacing(0f, MARKDOWN_LINE_SPACING_MULTIPLIER)
            }
        },
        update = { view ->
            view.setTextColor(resolvedColor.toArgb())
            view.setLinkTextColor(palette.accent.toArgb())
            view.setTextSize(TypedValue.COMPLEX_UNIT_SP, fontSize.value)
            if (view.tag != renderKey) {
                markwon.setMarkdown(view, markdown)
                view.tag = renderKey
                view.contentDescription = markdown
            }
        },
    )
}
