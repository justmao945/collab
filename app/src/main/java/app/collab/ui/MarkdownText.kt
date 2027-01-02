package app.collab.ui

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Color as AndroidColor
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
import androidx.compose.runtime.mutableIntStateOf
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
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.consumeAsFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.withContext

/**
 * TextView that resolves every table's cell layouts against the real measured content width
 * before StaticLayout builds the paragraph, so the table height reserved in [getSize] is exact.
 * When a table's cached geometry changes after StaticLayout exists (resize, font/theme change),
 * it rebuilds the text layout so reserved line boxes match the span's draw coordinates.
 */
internal class MarkdownTextView(context: Context) : TextView(context) {
    private var rebuildingTableLayout = false

    @SuppressLint("DrawAllocation") // Only on rare width/typeface table geometry changes, never per frame.
    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val width = MeasureSpec.getSize(widthMeasureSpec) - paddingLeft - paddingRight
        val spanned = text as? Spanned
        if (width > 0 && spanned != null && !rebuildingTableLayout) {
            var changed = false
            for (table in spanned.getSpans(0, spanned.length, MarkdownTableSpan::class.java)) {
                if (table.prepare(width, paint, currentTextColor)) changed = true
            }
            if (changed && layout != null) {
                rebuildingTableLayout = true
                try {
                    setText(SpannableStringBuilder(text), BufferType.SPANNABLE)
                } finally {
                    rebuildingTableLayout = false
                }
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

private data class MarkdownRenderRequest(
    val key: MarkdownRenderKey,
    val cacheResult: Boolean,
)

private data class DisplayedMarkdown(
    val key: MarkdownRenderKey,
    val spanned: Spanned,
)

private const val SPANNED_CACHE_SIZE = 32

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
 * Completed output is cached by markdown string and parsed off the main thread. Streaming rows
 * reveal characters at an even typewriter cadence (smoothing SSE bursts) and feed a conflated
 * background parser so stale intermediate parses are dropped instead of queued up.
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
    var revealedLength by remember { mutableIntStateOf(if (streaming) 0 else markdown.length) }
    LaunchedEffect(markdown, streaming) {
        if (!streaming) {
            revealedLength = markdown.length
            return@LaunchedEffect
        }
        if (revealedLength > markdown.length) revealedLength = markdown.length
        var lastNs = System.nanoTime()
        while (isActive && revealedLength < markdown.length) {
            delay(STREAM_REVEAL_TICK_MS)
            val nowNs = System.nanoTime()
            val dtMs = (nowNs - lastNs) / 1_000_000L
            lastNs = nowNs
            revealedLength = nextStreamingRevealLength(markdown, revealedLength, dtMs)
        }
    }
    val visibleMarkdown = if (streaming) {
        markdown.substring(0, revealedLength.coerceIn(0, markdown.length))
    } else {
        markdown
    }
    val renderKey = MarkdownRenderKey(
        markdown = visibleMarkdown,
        color = resolvedColor.toArgb(),
        fontSize = fontSize.value,
        style = style,
    )
    val requests = remember(markwon) { Channel<MarkdownRenderRequest>(Channel.CONFLATED) }
    var displayed by remember {
        mutableStateOf(cachedSpanned(renderKey)?.let { DisplayedMarkdown(renderKey, it) })
    }
    LaunchedEffect(markwon, requests) {
        requests.consumeAsFlow().collect { request ->
            val key = request.key
            val hit = cachedSpanned(key)
            if (hit != null) {
                displayed = DisplayedMarkdown(key, hit)
            } else {
                val spanned = withContext(markdownRenderDispatcher) {
                    markwon.toMarkdown(key.markdown)
                }
                if (request.cacheResult) storeSpanned(key, spanned)
                displayed = DisplayedMarkdown(key, spanned)
            }
        }
    }
    LaunchedEffect(renderKey, streaming) {
        requests.trySend(MarkdownRenderRequest(renderKey, cacheResult = !streaming))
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

