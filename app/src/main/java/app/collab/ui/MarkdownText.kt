package app.collab.ui

import android.graphics.Color as AndroidColor
import android.text.method.LinkMovementMethod
import android.util.TypedValue
import android.view.ViewGroup
import android.widget.TextView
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
import io.noties.markwon.Markwon
import io.noties.markwon.ext.strikethrough.StrikethroughPlugin
import io.noties.markwon.ext.tables.TablePlugin
import io.noties.markwon.core.CorePlugin

/**
 * Native Markwon rendering inside a TextView. No WebView and no HTML shell are involved.
 */
@Composable
fun MarkdownText(
    markdown: String,
    modifier: Modifier = Modifier,
    color: Color = Color.Unspecified,
    fontSize: TextUnit = 15.sp,
) {
    val context = LocalContext.current
    val markwon = remember(context) {
        Markwon.builder(context)
            .usePlugin(CorePlugin.create())
            .usePlugin(StrikethroughPlugin.create())
            .usePlugin(TablePlugin.create(context))
            .build()
    }
    val resolvedColor = color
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
                movementMethod = LinkMovementMethod.getInstance()
                linksClickable = true
                includeFontPadding = false
                setLineSpacing(0f, 1.18f)
            }
        },
        update = { view ->
            val argb = if (resolvedColor == Color.Unspecified) {
                view.currentTextColor.takeIf { view.tag == markdown } ?: AndroidColor.BLACK
            } else {
                resolvedColor.toArgb()
            }
            if (resolvedColor != Color.Unspecified) {
                view.setTextColor(argb)
                view.setLinkTextColor(resolvedColor.toArgb())
            }
            view.setTextSize(TypedValue.COMPLEX_UNIT_SP, fontSize.value)
            if (view.tag != markdown) {
                markwon.setMarkdown(view, markdown)
                view.tag = markdown
                view.contentDescription = markdown
            }
        },
    )
}
