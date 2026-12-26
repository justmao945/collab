package app.collab.ui

import android.graphics.Color as AndroidColor
import android.graphics.Typeface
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
import io.noties.markwon.AbstractMarkwonPlugin
import io.noties.markwon.Markwon
import io.noties.markwon.core.CorePlugin
import io.noties.markwon.core.MarkwonTheme
import io.noties.markwon.ext.strikethrough.StrikethroughPlugin
import io.noties.markwon.ext.tables.TablePlugin
import kotlin.math.max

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
    val accent = scheme.primary
    val codeBackground = scheme.surfaceVariant
    val muted = scheme.onSurfaceVariant
    val divider = scheme.outlineVariant
    val markwon = remember(context, accent, codeBackground, muted, divider, scheme.onSurface) {
        val density = context.resources.displayMetrics.density
        fun dp(value: Int): Int = (value * density).toInt()
        Markwon.builder(context)
            .usePlugin(CorePlugin.create())
            .usePlugin(StrikethroughPlugin.create())
            .usePlugin(TablePlugin.create(context))
            .usePlugin(
                object : AbstractMarkwonPlugin() {
                    override fun configureTheme(builder: MarkwonTheme.Builder) {
                        builder
                            .linkColor(accent.toArgb())
                            .isLinkUnderlined(true)
                            .blockMargin(dp(10))
                            .blockQuoteWidth(max(1, dp(3)))
                            .blockQuoteColor(accent.copy(alpha = 0.55f).toArgb())
                            .listItemColor(accent.copy(alpha = 0.7f).toArgb())
                            .bulletListItemStrokeWidth(max(1, dp(2)))
                            .codeTextColor(accent.toArgb())
                            .codeBackgroundColor(codeBackground.toArgb())
                            .codeBlockTextColor(scheme.onSurface.toArgb())
                            .codeBlockBackgroundColor(codeBackground.toArgb())
                            .codeBlockMargin(dp(10))
                            .codeTypeface(Typeface.MONOSPACE)
                            .codeBlockTypeface(Typeface.MONOSPACE)
                            .headingBreakHeight(0)
                            .headingBreakColor(divider.toArgb())
                            .headingTypeface(Typeface.create(Typeface.DEFAULT, Typeface.BOLD))
                            .headingTextSizeMultipliers(
                                floatArrayOf(1.45f, 1.28f, 1.14f, 1.04f, 1f, 0.95f),
                            )
                            .thematicBreakColor(divider.toArgb())
                            .thematicBreakHeight(max(1, dp(1)))
                    }
                },
            )
            .build()
    }
    val renderKey = MarkdownRenderKey(
        markdown = markdown,
        color = resolvedColor.toArgb(),
        fontSize = fontSize.value,
        themeKey = listOf(
            accent.toArgb(),
            codeBackground.toArgb(),
            muted.toArgb(),
            divider.toArgb(),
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
                setLineSpacing(0f, 1.32f)
            }
        },
        update = { view ->
            view.setTextColor(resolvedColor.toArgb())
            view.setLinkTextColor(accent.toArgb())
            view.setTextSize(TypedValue.COMPLEX_UNIT_SP, fontSize.value)
            if (view.tag != renderKey) {
                markwon.setMarkdown(view, markdown)
                view.tag = renderKey
                view.contentDescription = markdown
            }
        },
    )
}
