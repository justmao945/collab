package app.collab.ui

import android.content.Context
import android.graphics.Color as AndroidColor
import android.os.SystemClock
import android.text.Layout
import android.text.SpannableStringBuilder
import android.text.Spanned
import android.text.method.LinkMovementMethod
import android.util.LruCache
import android.util.TypedValue
import android.view.ViewGroup
import android.widget.TextView
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.TextUnit
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext

/**
 * TextView that resolves every table's cell layouts against the real measured content width
 * before StaticLayout builds the paragraph, so the table height reserved in [getSize] is exact.
 */
internal class MarkdownTextView(context: Context) : TextView(context) {
    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val width = MeasureSpec.getSize(widthMeasureSpec) - paddingLeft - paddingRight
        val spanned = text as? Spanned
        if (width > 0 && spanned != null) {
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
    val style: MarkdownStyle,
)

private data class DisplayedMarkdown(
    val key: MarkdownRenderKey,
    val spanned: Spanned,
)

private const val SPANNED_CACHE_SIZE = 32
private const val STREAM_RENDER_MIN_INTERVAL_MS = 80L

/** Process-wide cache of parsed Markwon output; theme, colour and size are part of the key. */
private val spannedCache = object : LruCache<MarkdownRenderKey, Spanned>(SPANNED_CACHE_SIZE) {}

/** Serialises background parsing so concurrent rows never race inside a shared Markwon. */
private val markdownRenderDispatcher = Dispatchers.Default.limitedParallelism(1)

private fun cachedSpanned(key: MarkdownRenderKey): Spanned? =
    synchronized(spannedCache) { spannedCache.get(key) }

private fun storeSpanned(key: MarkdownRenderKey, spanned: Spanned) {
    synchronized(spannedCache) { spannedCache.put(key, spanned) }
}

/**
 * Native Markwon rendering inside a TextView. No WebView and no HTML shell are involved.
 * Theme colors, block spacing, bullet tone and line height follow the active light/dark palette.
 *
 * Parsed output is cached by markdown string and parsed off the main thread. Streaming rows
 * coalesce deltas to at most one render per [STREAM_RENDER_MIN_INTERVAL_MS].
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
    streaming: Boolean = false,
    tag: String = "markdown_text",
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
        style = style,
    )
    val cached = remember(renderKey) { cachedSpanned(renderKey) }
    var displayed by remember {
        mutableStateOf(cached?.let { DisplayedMarkdown(renderKey, it) })
    }
    var lastRenderAt by remember { mutableLongStateOf(0L) }
    LaunchedEffect(renderKey, streaming) {
        val hit = cachedSpanned(renderKey)
        if (hit != null) {
            displayed = DisplayedMarkdown(renderKey, hit)
            return@LaunchedEffect
        }
        if (streaming) {
            val elapsed = SystemClock.uptimeMillis() - lastRenderAt
            if (elapsed < STREAM_RENDER_MIN_INTERVAL_MS) {
                delay(STREAM_RENDER_MIN_INTERVAL_MS - elapsed)
            }
        }
        val spanned = withContext(markdownRenderDispatcher) {
            markwon.toMarkdown(renderKey.markdown)
        }
        storeSpanned(renderKey, spanned)
        lastRenderAt = SystemClock.uptimeMillis()
        displayed = DisplayedMarkdown(renderKey, spanned)
    }
    val shown = displayed ?: return
    AndroidView(
        modifier = modifier.testTag(tag),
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
                hyphenationFrequency = Layout.HYPHENATION_FREQUENCY_NONE
                setLineSpacing(0f, MARKDOWN_LINE_SPACING_MULTIPLIER)
            }
        },
        update = { view ->
            view.setTextColor(resolvedColor.toArgb())
            view.setLinkTextColor(palette.accent.toArgb())
            view.setTextSize(TypedValue.COMPLEX_UNIT_SP, fontSize.value)
            if (view.tag != shown.key) {
                // Each view needs its own span container so the code-block background span can
                // point at this TextView; the cached parsed text itself stays shared.
                val bound = SpannableStringBuilder(shown.spanned)
                markwon.setParsedMarkdown(view, bound)
                view.tag = shown.key
                view.contentDescription = shown.key.markdown
            }
        },
    )
}

