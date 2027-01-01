package app.collab

import android.content.ContentValues
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Typeface
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import android.text.Layout
import android.text.SpannableStringBuilder
import android.text.Spanned
import android.text.StaticLayout
import android.text.TextPaint
import android.text.style.ReplacementSpan
import android.util.TypedValue
import android.view.View
import android.view.ViewGroup
import android.widget.TextView
import androidx.activity.ComponentActivity
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.width
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.unit.sp
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import app.collab.ui.CollabTheme
import app.collab.ui.MARKDOWN_LINE_SPACING_MULTIPLIER
import app.collab.ui.MARKDOWN_MEDIUM_FAMILY
import app.collab.ui.MarkdownInlineCodeTextSpan
import app.collab.ui.MarkdownTableSpan
import app.collab.ui.MarkdownText
import app.collab.ui.MarkdownTextView
import java.io.File
import java.io.FileOutputStream
import java.util.concurrent.atomic.AtomicInteger
import kotlin.math.abs
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/**
 * Phone-geometry regression coverage for inline code wrapping. The phone is 1080px wide at 3x
 * with 18dp content margins, leaving 972px of text width, and 15sp body text scaled to 45px
 * (fontScale 1.0) or 51.75px (fontScale 1.15). The test pins the rendered AndroidView to exactly
 * 972px and compensates for the AVD's density so the glyph pixel size matches the phone.
 *
 * It renders the real Compose [MarkdownText] (cached Spanned text + MarkdownTextView) in dark and
 * light themes, verifies that long inline code tokens wrap via normal StaticLayout line breaking
 * with no ReplacementSpan, no NBSP, no off-screen glyphs, no giant vertical gaps, and saves
 * screenshots to /sdcard/Pictures/collab-md-fix/.
 */
@RunWith(AndroidJUnit4::class)
class MarkdownInlineCodeWrapTest {
    @get:Rule
    val composeRule = createAndroidComposeRule<ComponentActivity>()

    private enum class Kind { HASH, CODE_SENTENCE, TABLE }

    private data class WrapCase(
        val id: String,
        val markdown: String,
        val kind: Kind,
        val writeToken: String,
        val hash: String? = null,
        val expectInlineCode: Boolean = false,
        val tokens: List<String> = emptyList(),
    )

    private data class RenderRequest(
        val case: WrapCase,
        val dark: Boolean,
        val fontScale: Float,
        val textSizeSp: Float,
        val expectedTextPx: Float,
    )

    private data class LayoutMetrics(
        val height: Int,
        val maxLineHeight: Int,
        val lineCount: Int,
    )

    private var current by mutableStateOf<RenderRequest?>(null)
    private val backgroundRef = AtomicInteger()
    private val inkRef = AtomicInteger()

    private val hash = "4384d26331ebc5a3a1a60075e082f50ac14af077"

    private val caseAMarkdown = "- 最新提交：`4384d26`（`$hash`）"
    private val caseAPlain = "- 最新提交：4384d26（$hash）"
    private val caseBMarkdown =
        "- Git state: On branch master, HEAD commit `$hash`, with a clean working tree " +
            "(no modified or untracked files reported)."
    private val caseBPlain =
        "- Git state: On branch master, HEAD commit $hash, with a clean working tree " +
            "(no modified or untracked files reported)."
    private val caseCSentence =
        "Run `npm run build --watch` then inspect `src/main.tsx` before shipping the release candidate."
    private val caseCTable = "| Field | Value |\n" +
        "| --- | --- |\n" +
        "| command | Run `npm run build --watch` in `src/main.tsx` |\n" +
        "| commit | `$hash` |"

    @Test
    fun hashCasesWrapCleanlyAtPhoneGeometryInDarkAndLightThemes() {
        startHarness()
        val cases = listOf(
            WrapCase(
                id = "A_markdown",
                markdown = caseAMarkdown,
                kind = Kind.HASH,
                writeToken = hash,
                hash = hash,
                expectInlineCode = true,
            ),
            WrapCase(
                id = "A_plain",
                markdown = caseAPlain,
                kind = Kind.HASH,
                writeToken = hash,
                hash = hash,
            ),
            WrapCase(
                id = "B_markdown",
                markdown = caseBMarkdown,
                kind = Kind.HASH,
                writeToken = hash,
                hash = hash,
                expectInlineCode = true,
            ),
            WrapCase(
                id = "B_plain",
                markdown = caseBPlain,
                kind = Kind.HASH,
                writeToken = hash,
                hash = hash,
            ),
        )
        for (dark in listOf(true, false)) {
            for (fontScale in listOf(1.0f, 1.15f)) {
                for (case in cases) runCase(case, dark, fontScale)
            }
        }
    }

    @Test
    fun spacesHyphensAndTableCellInlineCodeWrapCleanlyAtPhoneGeometry() {
        startHarness()
        val cases = listOf(
            WrapCase(
                id = "C_sentence",
                markdown = caseCSentence,
                kind = Kind.CODE_SENTENCE,
                writeToken = "npm run build --watch",
                expectInlineCode = true,
                tokens = listOf("npm run build --watch", "src/main.tsx"),
            ),
            WrapCase(
                id = "C_table",
                markdown = caseCTable,
                kind = Kind.TABLE,
                writeToken = hash,
                hash = hash,
                expectInlineCode = true,
                tokens = listOf("npm run build --watch", "src/main.tsx"),
            ),
        )
        for (dark in listOf(true, false)) {
            for (fontScale in listOf(1.0f, 1.15f)) {
                for (case in cases) runCase(case, dark, fontScale)
            }
        }
    }

    private fun startHarness() {
        composeRule.setContent {
            val request = current
            if (request != null) {
                CollabTheme(darkTheme = request.dark) {
                    val scheme = MaterialTheme.colorScheme
                    backgroundRef.set(scheme.background.toArgb())
                    inkRef.set(scheme.onSurface.toArgb())
                    Box(
                        modifier = Modifier
                            .fillMaxSize()
                            .background(scheme.background),
                    ) {
                        // Each case models a distinct timeline message with its own AndroidView.
                        key(request.case.id, request.dark, request.fontScale) {
                            MarkdownText(
                                markdown = request.case.markdown,
                                color = scheme.onSurface,
                                fontSize = request.textSizeSp.sp,
                                modifier = Modifier.width(
                                    with(LocalDensity.current) { TARGET_WIDTH_PX.toDp() },
                                ),
                            )
                        }
                    }
                }
            }
        }
    }

    private fun runCase(case: WrapCase, dark: Boolean, fontScale: Float) {
        val target = InstrumentationRegistry.getInstrumentation().targetContext
        val metrics = target.resources.displayMetrics
        val desiredTextPx = 15f * fontScale * PHONE_DENSITY
        val textSizeSp = desiredTextPx / metrics.scaledDensity
        val request = RenderRequest(case, dark, fontScale, textSizeSp, desiredTextPx)
        composeRule.runOnUiThread { current = request }
        composeRule.waitForIdle()
        val view = waitForView(request)
        composeRule.waitForIdle()

        val ink = inkRef.get()
        val background = backgroundRef.get()
        assertTrue(
            "expected phone text size ${desiredTextPx}px for ${case.id} at fontScale=$fontScale, " +
                "got ${view.textSize}px",
            abs(view.textSize - desiredTextPx) <= 0.5f,
        )
        assertEquals(
            "view must be exactly the phone content width ${TARGET_WIDTH_PX}px for ${case.id}",
            TARGET_WIDTH_PX,
            view.width,
        )
        assertEquals(
            "theme ink must be applied to ${case.id}",
            ink,
            view.currentTextColor,
        )
        val text = view.text as Spanned
        val layout = requireNotNull(view.layout)
        assertEquals(
            "layout width must match the view content width for ${case.id}",
            TARGET_WIDTH_PX,
            layout.width,
        )
        when (case.kind) {
            Kind.HASH -> verifyHashCase(request, view, text, layout, ink, background)
            Kind.CODE_SENTENCE -> verifyCodeSentence(request, view, text, layout, ink, background)
            Kind.TABLE -> verifyTable(request, view, text, layout, ink, background)
        }
        if (fontScale == 1.15f) captureScreenshot(request, view, background)
    }

    private fun waitForView(request: RenderRequest): MarkdownTextView {
        val viewRef = java.util.concurrent.atomic.AtomicReference<MarkdownTextView?>()
        try {
            composeRule.waitUntil(10_000) {
                composeRule.runOnUiThread {
                    viewRef.set(findMarkdownView(request.case.markdown))
                }
                val view = viewRef.get() ?: return@waitUntil false
                val raw = view.text?.toString().orEmpty()
                view.contentDescription == request.case.markdown &&
                    raw.contains(request.case.writeToken) &&
                    view.width == TARGET_WIDTH_PX &&
                    view.height > 0 &&
                    view.layout != null &&
                    abs(view.textSize - request.expectedTextPx) <= 0.5f &&
                    view.currentTextColor == inkRef.get()
            }
        } catch (error: Throwable) {
            val view = viewRef.get()
            val state = if (view == null) {
                "no MarkdownTextView"
            } else {
                val spanned = view.text as? Spanned
                val tables = spanned?.getSpans(0, spanned.length, MarkdownTableSpan::class.java)
                    .orEmpty()
                    .map { table ->
                        val start = spanned?.getSpanStart(table) ?: -1
                        val end = spanned?.getSpanEnd(table) ?: -1
                        val layoutLines = view.layout?.let { layout ->
                            (0 until layout.lineCount).joinToString(",") { line ->
                                "${layout.getLineStart(line)}-${layout.getLineEnd(line)}:" +
                                    "${layout.getLineTop(line)}-${layout.getLineBottom(line)}"
                            }
                        }
                        "card=${table.cardHeight()} rows=${table.rowCount()} stacked=${table.isStacked()} " +
                            "widths=${table.columnWidths().toList()} span=$start-$end lines=$layoutLines"
                    }
                "width=${view.width} height=${view.height} measuredHeight=${view.measuredHeight} " +
                    "textSize=${view.textSize} expectedTextSize=${request.expectedTextPx} " +
                    "color=${view.currentTextColor} ink=${inkRef.get()} " +
                    "layout=${view.layout?.let { "h=${it.height} lines=${it.lineCount} width=${it.width}" }} " +
                    "tables=$tables description=${view.contentDescription} text=${view.text}"
            }
            throw AssertionError(
                "Timed out waiting for ${request.case.id} dark=${request.dark} " +
                    "fontScale=${request.fontScale}: $state",
                error,
            )
        }
        return requireNotNull(viewRef.get()) { "no MarkdownTextView rendered for ${request.case.id}" }
    }

    private fun findMarkdownView(description: String): MarkdownTextView? {
        val views = mutableListOf<View>()
        fun collect(view: View) {
            views += view
            if (view is ViewGroup) {
                for (index in 0 until view.childCount) collect(view.getChildAt(index))
            }
        }
        collect(composeRule.activity.window.decorView)
        return views.filterIsInstance<MarkdownTextView>()
            .firstOrNull { it.contentDescription?.toString() == description }
    }

    private fun verifyHashCase(
        request: RenderRequest,
        view: MarkdownTextView,
        text: Spanned,
        layout: Layout,
        ink: Int,
        background: Int,
    ) {
        val case = request.case
        val raw = text.toString()
        assertFalse("inline code must not rewrite spaces to NBSP in ${case.id}", raw.contains('\u00A0'))
        val hashValue = requireNotNull(case.hash)
        val hashStart = raw.indexOf(hashValue)
        assertTrue("full hash must be present in ${case.id}: $raw", hashStart >= 0)
        val hashEnd = hashStart + hashValue.length
        assertEquals(hashValue, raw.substring(hashStart, hashEnd))
        assertTrue(
            "inline code must not be a ReplacementSpan in ${case.id}",
            text.getSpans(hashStart, hashEnd, ReplacementSpan::class.java).isEmpty(),
        )
        assertTrue(
            "no ReplacementSpan is expected in plain paragraph/list markdown ${case.id}",
            text.getSpans(0, text.length, ReplacementSpan::class.java).isEmpty(),
        )
        val inlineSpans = text.getSpans(0, text.length, MarkdownInlineCodeTextSpan::class.java)
        if (case.expectInlineCode) {
            assertTrue(
                "hash must be styled with MarkdownInlineCodeTextSpan in ${case.id}",
                inlineSpans.any {
                    text.getSpanStart(it) == hashStart && text.getSpanEnd(it) == hashEnd
                },
            )
            if (case.id == "A_markdown") {
                assertEquals("A_markdown has both short and full inline code tokens", 2, inlineSpans.size)
            }
            if (case.id == "B_markdown") {
                assertEquals("B_markdown has one inline code token", 1, inlineSpans.size)
            }
            for (span in inlineSpans) {
                assertInlineCodeStyle(view, text, span, ink, case.id)
                val start = text.getSpanStart(span)
                val end = text.getSpanEnd(span)
                assertFalse(
                    "inline code span must not contain NBSP in ${case.id}",
                    text.subSequence(start, end).any { it == '\u00A0' },
                )
            }
        } else {
            assertTrue(
                "plain variant ${case.id} must not contain inline code spans",
                inlineSpans.isEmpty(),
            )
        }
        verifyLayoutBounds(layout, case.id)
        verifyHashCharacterLayout(layout, hashStart, hashEnd, hashValue, case.id)
        val reference = referenceMetrics(view, text)
        assertTrue(
            "layout height ${layout.height} must stay close to plain text reference " +
                "${reference.height} for ${case.id}",
            layout.height <= reference.height + 1,
        )
        assertTrue(
            "layout height ${layout.height} must not be clipped below plain text reference " +
                "${reference.height} for ${case.id}",
            layout.height >= reference.height - 1,
        )
        verifyLineHeights(layout, reference, case.id)
        assertTrue(
            "inline code ink must have >= 4.5 contrast in ${case.id}: ${contrast(ink, background)}",
            contrast(ink, background) >= 4.5,
        )
    }

    private fun verifyCodeSentence(
        request: RenderRequest,
        view: MarkdownTextView,
        text: Spanned,
        layout: Layout,
        ink: Int,
        background: Int,
    ) {
        val case = request.case
        val raw = text.toString()
        assertFalse("inline code must not rewrite spaces to NBSP in ${case.id}", raw.contains('\u00A0'))
        for (token in case.tokens) {
            assertTrue("sentence must keep '$token' intact: $raw", raw.contains(token))
        }
        assertTrue("code sentence must wrap at phone width", layout.lineCount > 1)
        val spans = text.getSpans(0, text.length, MarkdownInlineCodeTextSpan::class.java)
            .sortedBy { text.getSpanStart(it) }
        assertEquals("both inline code tokens must render in ${case.id}", 2, spans.size)
        assertEquals(case.tokens[0], text.subSequence(text.getSpanStart(spans[0]), text.getSpanEnd(spans[0])).toString())
        assertEquals(case.tokens[1], text.subSequence(text.getSpanStart(spans[1]), text.getSpanEnd(spans[1])).toString())
        assertTrue(
            "sentence inline code must not use a ReplacementSpan in ${case.id}",
            text.getSpans(0, text.length, ReplacementSpan::class.java).isEmpty(),
        )
        for (span in spans) {
            assertInlineCodeStyle(view, text, span, ink, case.id)
            val start = text.getSpanStart(span)
            val end = text.getSpanEnd(span)
            assertFalse(
                "inline code span must keep real spaces in ${case.id}",
                text.subSequence(start, end).any { it == '\u00A0' },
            )
            verifySpanCharacterLayout(layout, start, end, case.id)
        }
        verifyLayoutBounds(layout, case.id)
        val reference = referenceMetrics(view, text)
        assertTrue(
            "sentence layout height ${layout.height} must stay close to plain reference " +
                "${reference.height} for ${case.id}",
            layout.height <= reference.height + 1,
        )
        assertTrue(
            "sentence layout height ${layout.height} must not be clipped for ${case.id}",
            layout.height >= reference.height - 1,
        )
        verifyLineHeights(layout, reference, case.id)
        assertTrue(
            "inline code ink must have >= 4.5 contrast in ${case.id}: ${contrast(ink, background)}",
            contrast(ink, background) >= 4.5,
        )
    }

    private fun verifyTable(
        request: RenderRequest,
        view: MarkdownTextView,
        text: Spanned,
        layout: Layout,
        ink: Int,
        background: Int,
    ) {
        val case = request.case
        val raw = text.toString()
        assertFalse("table markdown must not contain NBSP in ${case.id}", raw.contains('\u00A0'))
        val table = text.getSpans(0, text.length, MarkdownTableSpan::class.java).single()
        val hashValue = requireNotNull(case.hash)
        val hashStart = raw.indexOf(hashValue)
        assertTrue("table placeholder must contain the full hash in ${case.id}", hashStart >= 0)
        val hashEnd = hashStart + hashValue.length
        val replacementSpans = text.getSpans(hashStart, hashEnd, ReplacementSpan::class.java)
        assertTrue(
            "only the table card ReplacementSpan may cover table text in ${case.id}",
            replacementSpans.all { it is MarkdownTableSpan },
        )
        assertTrue("2-column table must stay a grid at phone width", !table.isStacked())
        assertEquals("2-column table must have two columns", 2, table.columnWidths().size)
        assertTrue("table cells must not be clipped horizontally", table.columnWidths().all { it > 0 })
        verifyLayoutBounds(layout, "${case.id} outer")

        var locatedHashCell = false
        var locatedCommandCell = false
        for (row in 0 until table.rowCount()) {
            for (column in 0 until table.columnWidths().size) {
                val cellText = table.cellText(row, column) ?: continue
                val cellLayout = table.cellLayout(row, column) ?: continue
                val cellRaw = cellText.toString()
                assertFalse(
                    "table cell text must not contain NBSP in ${case.id}",
                    cellRaw.contains('\u00A0'),
                )
                assertTrue(
                    "table cell inline code must not be a ReplacementSpan in ${case.id}",
                    cellText.getSpans(0, cellText.length, ReplacementSpan::class.java).isEmpty(),
                )
                val spans = cellText.getSpans(0, cellText.length, MarkdownInlineCodeTextSpan::class.java)
                if (cellRaw.contains(hashValue)) {
                    locatedHashCell = true
                    val cellHashStart = cellRaw.indexOf(hashValue)
                    val cellHashEnd = cellHashStart + hashValue.length
                    assertEquals(hashValue, cellRaw.substring(cellHashStart, cellHashEnd))
                    assertTrue(
                        "cell hash must be styled with MarkdownInlineCodeTextSpan in ${case.id}",
                        spans.any {
                            cellText.getSpanStart(it) == cellHashStart &&
                                cellText.getSpanEnd(it) == cellHashEnd
                        },
                    )
                    assertTrue(
                        "long hash in the table cell must wrap natively: ${cellLayout.lineCount} line(s)",
                        cellLayout.lineCount >= 2,
                    )
                    verifyLayoutBounds(cellLayout, "${case.id} cell($row,$column)")
                    verifyHashCharacterLayout(
                        cellLayout,
                        cellHashStart,
                        cellHashEnd,
                        hashValue,
                        "${case.id} cell($row,$column)",
                    )
                    val reference = referenceCellLayout(cellLayout)
                    val referenceMetrics = LayoutMetrics(
                        reference.height,
                        maxLineHeight(reference),
                        reference.lineCount,
                    )
                    assertTrue(
                        "table cell layout height ${cellLayout.height} must match plain reference " +
                            "${reference.height} in ${case.id}",
                        cellLayout.height <= reference.height + 1,
                    )
                    assertTrue(
                        "table cell layout height ${cellLayout.height} must not be clipped in ${case.id}",
                        cellLayout.height >= reference.height - 1,
                    )
                    verifyLineHeights(cellLayout, referenceMetrics, "${case.id} cell($row,$column)")
                }
                if (cellRaw.contains("npm run build --watch")) {
                    locatedCommandCell = true
                    assertTrue(
                        "table cell command must keep real spaces: $cellRaw",
                        cellRaw.contains("npm run build --watch"),
                    )
                    assertTrue(
                        "table cell command code must use inline code spans",
                        spans.isNotEmpty(),
                    )
                    verifyLayoutBounds(cellLayout, "${case.id} command cell($row,$column)")
                    for (span in spans) {
                        verifySpanCharacterLayout(
                            cellLayout,
                            cellText.getSpanStart(span),
                            cellText.getSpanEnd(span),
                            "${case.id} command cell($row,$column)",
                        )
                    }
                }
                for (span in spans) {
                    assertInlineCodeStyle(view, cellText, span, ink, case.id)
                }
            }
        }
        assertTrue("hash cell must be located in the table for ${case.id}", locatedHashCell)
        assertTrue("command cell must be located in the table for ${case.id}", locatedCommandCell)
        assertTrue(
            "inline code ink must have >= 4.5 contrast in ${case.id}: ${contrast(ink, background)}",
            contrast(ink, background) >= 4.5,
        )
    }

    private fun assertInlineCodeStyle(
        view: MarkdownTextView,
        text: Spanned,
        span: MarkdownInlineCodeTextSpan,
        expectedInk: Int,
        label: String,
    ) {
        val paint = TextPaint(view.paint)
        span.updateMeasureState(paint)
        assertEquals(
            "inline code must use medium body typeface in $label",
            Typeface.create(MARKDOWN_MEDIUM_FAMILY, Typeface.NORMAL),
            paint.typeface,
        )
        assertTrue("inline code must not be monospace in $label", paint.typeface != Typeface.MONOSPACE)
        assertEquals("inline code must use theme ink in $label", expectedInk, paint.color)
        assertEquals(
            "inline code must keep body text size in $label",
            view.paint.textSize,
            paint.textSize,
            0.01f,
        )
        assertEquals("inline code must paint no background in $label", 0, paint.bgColor)
        val start = text.getSpanStart(span)
        val end = text.getSpanEnd(span)
        assertTrue("inline code span must be non-empty in $label", end > start)
    }

    private fun verifyLayoutBounds(layout: Layout, label: String) {
        assertTrue("$label layout has no lines", layout.lineCount > 0)
        for (line in 0 until layout.lineCount) {
            assertTrue(
                "$label line $line left ${layout.getLineLeft(line)} must be >= -1",
                layout.getLineLeft(line) >= -1f,
            )
            assertTrue(
                "$label line $line right ${layout.getLineRight(line)} must be <= ${layout.width}",
                layout.getLineRight(line) <= layout.width + 1f,
            )
            assertTrue(
                "$label line $line top/bottom invalid",
                layout.getLineBottom(line) >= layout.getLineTop(line),
            )
            if (line + 1 < layout.lineCount) {
                assertTrue(
                    "$label lines $line/${line + 1} must not overlap or leave huge gaps: " +
                        "${layout.getLineBottom(line)} vs ${layout.getLineTop(line + 1)}",
                    abs(layout.getLineBottom(line) - layout.getLineTop(line + 1)) <= 2,
                )
            }
        }
    }

    private fun verifyHashCharacterLayout(
        layout: Layout,
        start: Int,
        end: Int,
        hashValue: String,
        label: String,
    ) {
        assertEquals(
            "$label layout text must contain the complete hash",
            hashValue,
            layout.text.subSequence(start, end).toString(),
        )
        var previousLine = -1
        for (index in start until end) {
            val line = layout.getLineForOffset(index)
            assertTrue("$label hash char $index line $line out of range", line in 0 until layout.lineCount)
            assertTrue(
                "$label hash char $index must lie inside its line bounds",
                index >= layout.getLineStart(line) && index < layout.getLineEnd(line),
            )
            if (previousLine >= 0) {
                assertTrue(
                    "$label hash lines must progress contiguously: $previousLine -> $line",
                    line == previousLine || line == previousLine + 1,
                )
            }
            previousLine = line
            val x = layout.getPrimaryHorizontal(index)
            assertTrue(
                "$label hash char $index x=$x must be inside [0, ${layout.width}]",
                x >= -0.5f && x <= layout.width + 0.5f,
            )
            if (index + 1 < end && layout.getLineForOffset(index + 1) == line) {
                val next = layout.getPrimaryHorizontal(index + 1)
                assertTrue(
                    "$label hash chars $index -> ${index + 1} must be ordered left-to-right: " +
                        "$x -> $next",
                    next >= x - 0.5f,
                )
            }
        }
    }

    private fun verifySpanCharacterLayout(layout: Layout, start: Int, end: Int, label: String) {
        var previousLine = -1
        for (index in start until end) {
            val line = layout.getLineForOffset(index)
            assertTrue("$label char $index line $line out of range", line in 0 until layout.lineCount)
            assertTrue(
                "$label char $index must lie inside its line bounds",
                index >= layout.getLineStart(line) && index < layout.getLineEnd(line),
            )
            if (previousLine >= 0) {
                assertTrue(
                    "$label span lines must progress contiguously: $previousLine -> $line",
                    line == previousLine || line == previousLine + 1,
                )
            }
            previousLine = line
            val x = layout.getPrimaryHorizontal(index)
            assertTrue(
                "$label char $index x=$x must be inside [0, ${layout.width}]",
                x >= -0.5f && x <= layout.width + 0.5f,
            )
            if (index + 1 < end && layout.getLineForOffset(index + 1) == line) {
                val next = layout.getPrimaryHorizontal(index + 1)
                assertTrue(
                    "$label chars $index -> ${index + 1} must be ordered left-to-right: $x -> $next",
                    next >= x - 0.5f,
                )
            }
        }
    }

    private fun verifyLineHeights(layout: Layout, reference: LayoutMetrics, label: String) {
        for (line in 0 until layout.lineCount) {
            val height = layout.getLineBottom(line) - layout.getLineTop(line)
            assertTrue(
                "$label line $line height $height must not contain giant gaps or overlap " +
                    "(reference max line height ${reference.maxLineHeight})",
                height <= reference.maxLineHeight + 2,
            )
        }
    }

    private fun referenceMetrics(view: MarkdownTextView, text: Spanned): LayoutMetrics {
        lateinit var result: LayoutMetrics
        InstrumentationRegistry.getInstrumentation().runOnMainSync {
            val reference = TextView(view.context).apply {
                layoutParams = ViewGroup.LayoutParams(
                    TARGET_WIDTH_PX,
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                )
                setPadding(0, 0, 0, 0)
                includeFontPadding = false
                hyphenationFrequency = Layout.HYPHENATION_FREQUENCY_NONE
                setLineSpacing(0f, MARKDOWN_LINE_SPACING_MULTIPLIER)
                setTextSize(TypedValue.COMPLEX_UNIT_PX, view.textSize)
                setTypeface(view.typeface)
                setTextColor(view.currentTextColor)
                this.text = copyWithoutReplacementSpans(text)
            }
            val widthSpec = View.MeasureSpec.makeMeasureSpec(TARGET_WIDTH_PX, View.MeasureSpec.EXACTLY)
            val heightSpec = View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED)
            reference.measure(widthSpec, heightSpec)
            reference.layout(0, 0, reference.measuredWidth, reference.measuredHeight)
            val referenceLayout = requireNotNull(reference.layout)
            result = LayoutMetrics(
                referenceLayout.height,
                maxLineHeight(referenceLayout),
                referenceLayout.lineCount,
            )
        }
        return result
    }

    private fun referenceCellLayout(cellLayout: StaticLayout): StaticLayout {
        lateinit var result: StaticLayout
        InstrumentationRegistry.getInstrumentation().runOnMainSync {
            val source = cellLayout.text as Spanned
            val copy = copyWithoutReplacementSpans(source)
            result = StaticLayout.Builder.obtain(
                copy,
                0,
                copy.length,
                TextPaint(cellLayout.paint),
                cellLayout.width,
            )
                .setLineSpacing(0f, MARKDOWN_LINE_SPACING_MULTIPLIER)
                .setIncludePad(false)
                .build()
        }
        return result
    }

    private fun copyWithoutReplacementSpans(source: Spanned): Spanned {
        val copy = SpannableStringBuilder(source.toString())
        for (span in source.getSpans(0, source.length, Any::class.java)) {
            if (span is ReplacementSpan) continue
            val start = source.getSpanStart(span)
            val end = source.getSpanEnd(span)
            if (start >= 0 && end >= 0) copy.setSpan(span, start, end, source.getSpanFlags(span))
        }
        return copy
    }

    private fun maxLineHeight(layout: Layout): Int =
        (0 until layout.lineCount).maxOfOrNull {
            layout.getLineBottom(it) - layout.getLineTop(it)
        } ?: 0

    private fun captureScreenshot(request: RenderRequest, view: MarkdownTextView, background: Int) {
        val bitmap = Bitmap.createBitmap(view.width, view.height, Bitmap.Config.ARGB_8888)
        composeRule.runOnUiThread {
            val canvas = Canvas(bitmap)
            canvas.drawColor(background)
            view.draw(canvas)
        }
        var nonBackground = 0
        for (y in 0 until bitmap.height step 3) {
            for (x in 0 until bitmap.width step 3) {
                if (bitmap.getPixel(x, y) != background) nonBackground++
            }
        }
        assertTrue(
            "screenshot for ${request.case.id} must contain rendered text",
            nonBackground > 20,
        )
        val name = "${request.case.id}_${if (request.dark) "dark" else "light"}_font115.png"
        saveScreenshot(bitmap, name)
    }

    private fun saveScreenshot(bitmap: Bitmap, name: String): String {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            val resolver = context.contentResolver
            val collection = MediaStore.Images.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)
            runCatching {
                resolver.delete(
                    collection,
                    "${MediaStore.Images.Media.DISPLAY_NAME} = ?",
                    arrayOf(name),
                )
            }
            val values = ContentValues().apply {
                put(MediaStore.Images.Media.DISPLAY_NAME, name)
                put(MediaStore.Images.Media.MIME_TYPE, "image/png")
                put(
                    MediaStore.Images.Media.RELATIVE_PATH,
                    "${Environment.DIRECTORY_PICTURES}/collab-md-fix",
                )
                put(MediaStore.Images.Media.IS_PENDING, 1)
            }
            val uri = resolver.insert(collection, values)
                ?: error("Could not allocate MediaStore image for $name")
            resolver.openOutputStream(uri)?.use { out ->
                assertTrue(
                    "PNG compression failed for $name",
                    bitmap.compress(Bitmap.CompressFormat.PNG, 100, out),
                )
            } ?: error("Could not open MediaStore output stream for $name")
            val done = ContentValues().apply { put(MediaStore.Images.Media.IS_PENDING, 0) }
            resolver.update(uri, done, null, null)
            return uri.toString()
        }
        val dir = File(
            Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_PICTURES),
            "collab-md-fix",
        )
        assertTrue("could not create $dir", dir.mkdirs() || dir.isDirectory)
        val file = File(dir, name)
        FileOutputStream(file).use { out ->
            assertTrue(
                "PNG compression failed for $file",
                bitmap.compress(Bitmap.CompressFormat.PNG, 100, out),
            )
        }
        return file.absolutePath
    }

    private fun contrast(foreground: Int, background: Int): Double {
        val l1 = relativeLuminance(foreground)
        val l2 = relativeLuminance(background)
        return (maxOf(l1, l2) + 0.05) / (minOf(l1, l2) + 0.05)
    }

    private fun relativeLuminance(color: Int): Double {
        fun channel(value: Int): Double {
            val c = value / 255.0
            return if (c <= 0.04045) c / 12.92 else Math.pow((c + 0.055) / 1.055, 2.4)
        }
        return 0.2126 * channel((color shr 16) and 0xFF) +
            0.7152 * channel((color shr 8) and 0xFF) +
            0.0722 * channel(color and 0xFF)
    }

    private companion object {
        const val TARGET_WIDTH_PX = 972
        const val PHONE_DENSITY = 3f
    }
}
