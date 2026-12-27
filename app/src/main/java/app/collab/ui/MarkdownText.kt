package app.collab.ui

import android.graphics.Color as AndroidColor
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
        codeBackground = scheme.surfaceVariant,
        codeInk = scheme.onPrimaryContainer,
        preBackground = scheme.surfaceContainerLow,
        preInk = scheme.onSurface,
        border = scheme.outlineVariant,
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
            palette.codeBackground.toArgb(),
            palette.codeInk.toArgb(),
            palette.preBackground.toArgb(),
            palette.preInk.toArgb(),
            palette.border.toArgb(),
        ),
    )
    AndroidView(
        modifier = modifier.testTag("markdown_text"),
        factory = { ctx ->
            TextView(ctx).apply {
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
                setLineSpacing(0f, 1.5f)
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
