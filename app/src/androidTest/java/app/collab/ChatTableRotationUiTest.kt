package app.collab

import android.content.pm.ActivityInfo
import android.graphics.Bitmap
import android.graphics.Canvas
import android.text.Spanned
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import androidx.compose.ui.test.junit4.createEmptyComposeRule
import androidx.lifecycle.ViewModelProvider
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import app.collab.db.TimelineMessageEntity
import app.collab.ui.MarkdownTableSpan
import app.collab.ui.MarkdownTextView
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/** Real MainActivity portrait -> landscape -> portrait rotation check for Markdown tables. */
@RunWith(AndroidJUnit4::class)
class ChatTableRotationUiTest {
    @get:Rule
    val composeRule = createEmptyComposeRule()

    private lateinit var app: CollabApplication
    private var scenario: ActivityScenario<MainActivity>? = null

    @Before
    fun setUp() {
        app = CollabTestSupport.app()
        CollabTestSupport.grantPermissions()
        assertTrue(runBlocking { app.container.resetForTests(FakeUiNodeGateway(), FakeUiKimiGateway()) })
        runBlocking {
            val dao = app.container.stores!!.database.timelineDao()
            dao.upsert(
                TimelineMessageEntity(
                    id = "u-rot",
                    role = "user",
                    content = "列出备选名字",
                    createdAt = 1L,
                    status = "complete",
                ),
            )
            dao.upsert(
                TimelineMessageEntity(
                    id = "a-rot",
                    role = "assistant",
                    content = "下面是备选方案：\n\n" +
                        "| 中文名 | 英文名 | 感觉 |\n| --- | --- | --- |\n" +
                        "| 格物 | Gewu | 偏理性探索，兼顾信息获取 |\n" +
                        "| 游刃 | Youren | 强调顺手、干净利落 |\n" +
                        "| 小造 | Craft | 自己动手造小工具 |\n\n表格后的说明文字。",
                    createdAt = 2L,
                    status = "complete",
                ),
            )
        }
    }

    @After
    fun tearDown() {
        runCatching { scenario?.close() }
        scenario = null
        runCatching { runBlocking { app.container.closeForTests() } }
    }

    @Test
    fun tableKeepsDividersAlignedAcrossLandscapeAndPortrait() {
        val launched = ActivityScenario.launch(MainActivity::class.java)
        scenario = launched
        launched.onActivity { activity ->
            activity.window.clearFlags(WindowManager.LayoutParams.FLAG_SECURE)
            ViewModelProvider(activity)
        }
        composeRule.waitForIdle()

        val initial = requireViewAndTable("initial")
        assertEquals(4, initial.second.rowCount())
        assertDividersMatchLayout("initial portrait", initial.first, initial.second)

        val initialW = initial.first.width
        launched.onActivity { it.requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_LANDSCAPE }
        awaitAligned(label = "landscape", predicate = { v -> kotlin.math.abs(v.width - initialW) > 50 })
        val landscape = requireViewAndTable("landscape")
        assertDividersMatchLayout("landscape", landscape.first, landscape.second)
        val landW = landscape.first.width

        launched.onActivity { it.requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_PORTRAIT }
        awaitAligned(label = "portrait back", predicate = { v -> kotlin.math.abs(v.width - landW) > 50 })
        composeRule.waitForIdle()
        val portrait = requireViewAndTable("rotated portrait")
        assertDividersMatchLayout("portrait after rotation", portrait.first, portrait.second)
        RedesignScreens.capture("table_after_rotation_portrait")
    }

    private fun assertDividersMatchLayout(label: String, view: MarkdownTextView, table: MarkdownTableSpan) {
        val text = view.text as Spanned
        val layout = view.layout ?: error("$label: no layout")
        val line = layout.getLineForOffset(text.getSpanStart(table))
        val tableTop = layout.getLineTop(line)
        val paragraphLine = layout.getLineForOffset(text.getSpanEnd(table))
        assertTrue("paragraph follows table on its own line", paragraphLine > line)
        val gap = layout.getLineTop(paragraphLine) - (tableTop + table.cardHeight())
        assertTrue(
            "$label: gap after table=$gap matches expected ${table.gapAfterPx()}",
            kotlin.math.abs(gap - table.gapAfterPx()) <= 4,
        )
        assertEquals(
            "$label: grid columns fill view content width",
            view.width,
            table.columnWidths().sum(),
        )
        val bitmap = Bitmap.createBitmap(view.width, view.height, Bitmap.Config.ARGB_8888)
        view.draw(Canvas(bitmap))
        val stylePadV = 8 * view.context.resources.displayMetrics.density
        val probeX = (12 * view.context.resources.displayMetrics.density).toInt()
        for (row in 1 until table.rowCount()) {
            val lineY = (tableTop + table.rowTop(row)).toInt()
            val dividerPixel = bitmap.getPixel(probeX, lineY)
            val cleanAbove = bitmap.getPixel(probeX, (lineY - stylePadV / 2).toInt())
            assertTrue(
                "$label: row $row has a visible divider at its boundary y=$lineY (divider=$dividerPixel bg=$cleanAbove)",
                dividerPixel != cleanAbove,
            )
        }
    }

    private fun awaitAligned(label: String, predicate: (MarkdownTextView) -> Boolean) {
        try {
            composeRule.waitUntil(10_000) {
                findViewAndTable()?.let { (v, t) -> predicate(v) && tableMatches(v, t) } == true
            }
        } catch (e: Exception) {
            val snap = findViewAndTable()?.let { (v, t) ->
                val text = v.text as Spanned
                val layout = v.layout
                val line = layout.getLineForOffset(text.getSpanStart(t))
                val pLine = layout.getLineForOffset(text.getSpanEnd(t))
                val gap = layout.getLineTop(pLine) - (layout.getLineTop(line) + t.cardHeight())
                "viewW=${v.width} viewH=${v.height} cols=${t.columnWidths().toList()} cardH=${t.cardHeight()} gap=$gap expectedGap=${t.gapAfterPx()}"
            } ?: "no view"
            throw AssertionError("$label timeout: $snap", e)
        }
    }

    private fun tableMatches(view: MarkdownTextView, table: MarkdownTableSpan): Boolean {
        val layout = view.layout ?: return false
        val text = view.text as? Spanned ?: return false
        val line = layout.getLineForOffset(text.getSpanStart(table))
        val top = layout.getLineTop(line)
        val paragraphLine = layout.getLineForOffset(text.getSpanEnd(table))
        if (paragraphLine <= line) return false
        val gap = layout.getLineTop(paragraphLine) - (top + table.cardHeight())
        val hOk = kotlin.math.abs(gap - table.gapAfterPx()) <= 4
        return hOk && table.columnWidths().sum() == view.width && view.width > 0
    }

    private fun findViewAndTable(): Pair<MarkdownTextView, MarkdownTableSpan>? {
        val activity = scenario ?: return null
        var result: Pair<MarkdownTextView, MarkdownTableSpan>? = null
        activity.onActivity { act ->
            val views = mutableListOf<View>()
            fun collect(v: View) {
                views += v
                if (v is ViewGroup) for (i in 0 until v.childCount) collect(v.getChildAt(i))
            }
            collect(act.window.decorView)
            for (view in views.filterIsInstance<MarkdownTextView>()) {
                val spanned = view.text as? Spanned ?: continue
                val tables = spanned.getSpans(0, spanned.length, MarkdownTableSpan::class.java)
                if (tables.size == 1 && view.layout != null) {
                    result = view to tables[0]
                    break
                }
            }
        }
        return result
    }

    private fun requireViewAndTable(label: String): Pair<MarkdownTextView, MarkdownTableSpan> {
        InstrumentationRegistry.getInstrumentation().waitForIdleSync()
        composeRule.waitUntil(10_000) { findViewAndTable() != null }
        return findViewAndTable() ?: error("table view missing: $label")
    }
}
