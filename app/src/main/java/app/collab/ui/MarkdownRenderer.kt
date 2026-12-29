package app.collab.ui

import android.content.Context
import android.graphics.Typeface
import android.text.Layout
import android.text.Spannable
import android.text.SpannableStringBuilder
import android.text.Spanned
import android.widget.TextView
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.toArgb
import io.noties.markwon.Markwon
import io.noties.markwon.MarkwonSpansFactory
import io.noties.markwon.MarkwonVisitor
import io.noties.markwon.SpanFactory
import io.noties.markwon.core.CoreProps
import io.noties.markwon.core.CorePlugin
import io.noties.markwon.core.MarkwonTheme
import io.noties.markwon.ext.strikethrough.StrikethroughPlugin
import java.lang.ref.WeakReference
import java.text.BreakIterator
import kotlin.math.max
import org.commonmark.ext.gfm.tables.TableBlock
import org.commonmark.ext.gfm.tables.TableBody
import org.commonmark.ext.gfm.tables.TableCell
import org.commonmark.ext.gfm.tables.TableHead
import org.commonmark.ext.gfm.tables.TableRow
import org.commonmark.ext.gfm.tables.TablesExtension
import org.commonmark.parser.Parser
import org.commonmark.node.BulletList
import org.commonmark.node.Code
import org.commonmark.node.FencedCodeBlock
import org.commonmark.node.Heading
import org.commonmark.node.IndentedCodeBlock
import org.commonmark.node.ListBlock
import org.commonmark.node.ListItem
import org.commonmark.node.Node
import org.commonmark.node.OrderedList
import org.commonmark.node.Paragraph
import org.commonmark.node.ThematicBreak

/** Theme-derived Markdown colors; one source for both light and dark palettes. */
internal data class MarkdownPalette(
    val accent: Color,
    val codeInk: Color,
    val preInk: Color,
    val border: Color,
)

/** Pixel dimensions and colors used by the native Markwon renderer and its spans. */
internal data class MarkdownStyle(
    val accent: Int,
    val codeInk: Int,
    val preInk: Int,
    val border: Int,
    val divider: Int,
    val blockQuoteColor: Int,
    val listItemColor: Int,
    val blockMargin: Int,
    val blockQuoteWidth: Int,
    val bulletStrokeWidth: Int,
    val thematicBreakHeight: Int,
    val borderWidth: Int,
    val codeHorizontalPadding: Int,
    val codeVerticalPadding: Int,
    val codeRadius: Int,
    val inlineHorizontalPadding: Int,
    val inlineOuterGap: Int,
    val paragraphSpacing: Int,
    val listItemSpacing: Int,
    val listSpacing: Int,
    val headingTopSpacing: Int,
    val headingBottomSpacing: Int,
    val codeBottomSpacing: Int,
    val thematicBreakSpacing: Int,
    val tableCellPadding: Int,
    val tableCellVerticalPadding: Int,
    val tableRadius: Int,
) {
    companion object {
        fun create(context: Context, palette: MarkdownPalette): MarkdownStyle {
            val density = context.resources.displayMetrics.density
            val accent = palette.accent.toArgb()
            fun dp(value: Int): Int = (value * density).toInt()
            fun stroke(value: Int): Int = max(1, dp(value))
            return MarkdownStyle(
                accent = accent,
                codeInk = palette.codeInk.toArgb(),
                preInk = palette.preInk.toArgb(),
                border = palette.border.toArgb(),
                divider = palette.border.toArgb(),
                blockQuoteColor = accent,
                listItemColor = accent,
                blockMargin = dp(12),
                blockQuoteWidth = stroke(3),
                bulletStrokeWidth = stroke(2),
                thematicBreakHeight = stroke(1),
                borderWidth = stroke(1),
                codeHorizontalPadding = dp(12),
                codeVerticalPadding = dp(10),
                codeRadius = dp(12),
                inlineHorizontalPadding = dp(5),
                inlineOuterGap = dp(3),
                paragraphSpacing = dp(8),
                listItemSpacing = dp(2),
                listSpacing = dp(6),
                headingTopSpacing = dp(12),
                headingBottomSpacing = dp(5),
                codeBottomSpacing = dp(8),
                thematicBreakSpacing = dp(8),
                tableCellPadding = dp(10),
                tableCellVerticalPadding = dp(8),
                tableRadius = dp(12),
            )
        }
    }
}

/** Removes the trailing newline(s) Markdown code nodes keep, without touching code indentation. */
internal fun normalizeMarkdownCodeBlock(literal: String): String {
    if (literal.isEmpty()) return literal
    val normalized = literal.replace("\r\n", "\n").replace('\r', '\n')
    return normalized.trimEnd('\n')
}

internal const val MARKDOWN_LINE_SPACING_MULTIPLIER = 1.5f

internal fun buildMarkdown(context: Context, style: MarkdownStyle): Markwon =
    Markwon.builderNoCore(context)
        .usePlugin(StrikethroughPlugin.create())
        .usePlugin(MarkdownCorePlugin(style))
        .build()

/** True when anything follows this block in its own container or an ancestor's container. */
internal fun hasFollowingContent(node: Node): Boolean {
    var current: Node? = node
    while (current != null) {
        if (current.next != null) return true
        current = current.parent
    }
    return false
}

/**
 * Replaces Markwon's CorePlugin instead of layering another plugin beside it. This matters in
 * minified builds: R8 can merge plugin classes, and Markwon 4.6.2's RegistryImpl uses
 * CorePlugin.class.isAssignableFrom(...) while ordering plugins, which can otherwise run the
 * stock CorePlugin after our overrides and restore NBSP code padding/native code backgrounds.
 */
private class MarkdownCorePlugin(private val style: MarkdownStyle) : CorePlugin() {
    private val clusterIterator = BreakIterator.getCharacterInstance()

    override fun configureParser(builder: Parser.Builder) {
        super.configureParser(builder)
        builder.extensions(listOf(TablesExtension.create()))
    }

    override fun configureTheme(builder: MarkwonTheme.Builder) {
        builder
            .linkColor(style.accent)
            .isLinkUnderlined(true)
            .blockMargin(style.blockMargin)
            .blockQuoteWidth(style.blockQuoteWidth)
            .blockQuoteColor(style.blockQuoteColor)
            .listItemColor(style.listItemColor)
            .bulletListItemStrokeWidth(style.bulletStrokeWidth)
            .headingBreakHeight(0)
            .headingBreakColor(style.divider)
            .headingTypeface(Typeface.create(Typeface.DEFAULT, Typeface.BOLD))
            .headingTextSizeMultipliers(
                floatArrayOf(1.45f, 1.28f, 1.14f, 1.04f, 1f, 0.95f),
            )
            .thematicBreakColor(style.divider)
            .thematicBreakHeight(style.thematicBreakHeight)
    }

    override fun configureVisitor(builder: MarkwonVisitor.Builder) {
        super.configureVisitor(builder)
        builder.blockHandler(object : MarkwonVisitor.BlockHandler {
            override fun blockStart(visitor: MarkwonVisitor, node: Node) {
                visitor.ensureNewLine()
            }

            override fun blockEnd(visitor: MarkwonVisitor, node: Node) {
                if (visitor.hasNext(node)) visitor.ensureNewLine()
            }
        })
        builder.on(Paragraph::class.java, object : MarkwonVisitor.NodeVisitor<Paragraph> {
            override fun visit(visitor: MarkwonVisitor, node: Paragraph) = visitParagraph(visitor, node)
        })
        builder.on(Heading::class.java, object : MarkwonVisitor.NodeVisitor<Heading> {
            override fun visit(visitor: MarkwonVisitor, node: Heading) = visitHeading(visitor, node)
        })
        builder.on(FencedCodeBlock::class.java, object : MarkwonVisitor.NodeVisitor<FencedCodeBlock> {
            override fun visit(visitor: MarkwonVisitor, node: FencedCodeBlock) {
                visitCodeBlock(visitor, node.literal, node)
            }
        })
        builder.on(IndentedCodeBlock::class.java, object : MarkwonVisitor.NodeVisitor<IndentedCodeBlock> {
            override fun visit(visitor: MarkwonVisitor, node: IndentedCodeBlock) {
                visitCodeBlock(visitor, node.literal, node)
            }
        })
        builder.on(BulletList::class.java, object : MarkwonVisitor.NodeVisitor<BulletList> {
            override fun visit(visitor: MarkwonVisitor, node: BulletList) = visitList(visitor, node)
        })
        builder.on(OrderedList::class.java, object : MarkwonVisitor.NodeVisitor<OrderedList> {
            override fun visit(visitor: MarkwonVisitor, node: OrderedList) = visitList(visitor, node)
        })
        builder.on(ThematicBreak::class.java, object : MarkwonVisitor.NodeVisitor<ThematicBreak> {
            override fun visit(visitor: MarkwonVisitor, node: ThematicBreak) = visitThematicBreak(visitor, node)
        })
        builder.on(Code::class.java, object : MarkwonVisitor.NodeVisitor<Code> {
            override fun visit(visitor: MarkwonVisitor, node: Code) {
                val start = visitor.length()
                val literal = node.literal
                visitor.builder().append(literal)
                val end = visitor.length()
                if (end <= start) return
                visitor.setSpansForNodeOptional(node, start)
                addInlineCodePadding(visitor, literal, start)
            }
        })
        builder.on(TableBlock::class.java, object : MarkwonVisitor.NodeVisitor<TableBlock> {
            override fun visit(visitor: MarkwonVisitor, node: TableBlock) = visitTable(visitor, node)
        })
    }

    override fun configureSpansFactory(builder: MarkwonSpansFactory.Builder) {
        super.configureSpansFactory(builder)
        builder.setFactory(Code::class.java, SpanFactory { _, _ ->
            MarkdownInlineCodeSpan(
                textColor = style.codeInk,
                textSizeRatio = INLINE_CODE_SIZE_RATIO,
            )
        })
        val codeBlockFactory = SpanFactory { _, _ ->
            MarkdownCodeBlockSpan(
                textColor = style.preInk,
                horizontalPadding = style.codeHorizontalPadding,
                verticalPadding = style.codeVerticalPadding,
                textSizeRatio = CODE_BLOCK_SIZE_RATIO,
            )
        }
        builder.setFactory(FencedCodeBlock::class.java, codeBlockFactory)
        builder.setFactory(IndentedCodeBlock::class.java, codeBlockFactory)
    }

    override fun beforeSetText(view: TextView, text: Spanned) {
        super.beforeSetText(view, text)
        val spannable = text as? Spannable ?: return
        if (text.isEmpty()) return
        val blockRuns = spannable.getSpans(0, text.length, MarkdownCodeBlockSpan::class.java)
            .map { span ->
                MarkdownSpanRange(span, spannable.getSpanStart(span), spannable.getSpanEnd(span))
            }
            .filter { it.start >= 0 && it.end > it.start }
        if (blockRuns.isNotEmpty()) {
            val background = MarkdownBackgroundSpan(
                viewRef = WeakReference(view),
                blockRuns = blockRuns,
                blockRadius = style.codeRadius.toFloat(),
                blockBorderColor = style.border,
                blockBorderWidth = style.borderWidth.toFloat(),
            )
            spannable.setSpan(background, 0, text.length, Spanned.SPAN_INCLUSIVE_INCLUSIVE)
        }
    }

    private fun visitTable(visitor: MarkwonVisitor, table: TableBlock) {
        visitor.blockStart(table)
        val rows = ArrayList<List<MarkdownTableCell>>()
        var headerRows = 0
        var section = table.firstChild
        while (section != null) {
            when (section) {
                is TableHead -> {
                    var row = section.firstChild
                    while (row != null) {
                        if (row is TableRow) {
                            rows.add(extractTableRow(visitor, row))
                            headerRows++
                        }
                        row = row.next
                    }
                }
                is TableBody -> {
                    var row = section.firstChild
                    while (row != null) {
                        if (row is TableRow) rows.add(extractTableRow(visitor, row))
                        row = row.next
                    }
                }
                is TableRow -> rows.add(extractTableRow(visitor, section))
            }
            section = section.next
        }
        val plain = rows.joinToString("\n") { row ->
            row.joinToString(" ") { cell -> cell.text.toString() }
        }
        val start = visitor.length()
        if (plain.isNotEmpty()) visitor.builder().append(plain)
        visitor.blockEnd(table)
        if (plain.isNotEmpty()) {
            // Setting the span after blockEnd includes the table's trailing newline, so the
            // paragraph line starts immediately after the card's real layout gap.
            visitor.setSpans(
                start,
                MarkdownTableSpan(
                    spanStart = start,
                    rows = rows,
                    headerRows = headerRows,
                    gapAfter = if (hasFollowingContent(table)) style.paragraphSpacing else 0,
                    borderColor = style.border,
                    borderWidth = style.borderWidth.toFloat(),
                    radius = style.tableRadius.toFloat(),
                    cellHorizontalPadding = style.tableCellPadding,
                    cellVerticalPadding = style.tableCellVerticalPadding,
                ),
            )
        }
    }

    private fun extractTableRow(visitor: MarkwonVisitor, row: TableRow): List<MarkdownTableCell> {
        val cells = ArrayList<MarkdownTableCell>()
        var node = row.firstChild
        while (node != null) {
            if (node is TableCell) {
                val start = visitor.length()
                visitor.visitChildren(node)
                val end = visitor.length()
                val cellText = SpannableStringBuilder(visitor.builder().subSequence(start, end))
                visitor.builder().removeFromEnd(start)
                for (i in cellText.length - 1 downTo 0) {
                    if (cellText[i] == '\n' || cellText[i] == '\r') cellText.replace(i, i + 1, " ")
                }
                cells.add(MarkdownTableCell(cellText, tableAlignment(node.alignment)))
            }
            node = node.next
        }
        return cells
    }

    private fun tableAlignment(alignment: TableCell.Alignment?): Layout.Alignment = when (alignment) {
        TableCell.Alignment.CENTER -> Layout.Alignment.ALIGN_CENTER
        TableCell.Alignment.RIGHT -> Layout.Alignment.ALIGN_OPPOSITE
        else -> Layout.Alignment.ALIGN_NORMAL
    }

    private fun visitParagraph(visitor: MarkwonVisitor, node: Paragraph) {
        val tight = isInTightList(node)
        if (!tight) visitor.blockStart(node)
        val start = visitor.length()
        visitor.visitChildren(node)
        val end = visitor.length()
        if (end > start && hasFollowingContent(node)) {
            val spacing = if (node.parent is ListItem) style.listItemSpacing else style.paragraphSpacing
            if (spacing > 0) visitor.setSpans(start, MarkdownSpacingSpan(bottomSpacing = spacing))
        }
        if (!tight) visitor.blockEnd(node)
    }

    private fun visitHeading(visitor: MarkwonVisitor, node: Heading) {
        visitor.blockStart(node)
        val start = visitor.length()
        visitor.visitChildren(node)
        CoreProps.HEADING_LEVEL.set(visitor.renderProps(), node.level)
        visitor.setSpansForNodeOptional(node, start)
        val end = visitor.length()
        if (end > start) {
            val top = if (start > 0) style.headingTopSpacing else 0
            val bottom = if (hasFollowingContent(node)) style.headingBottomSpacing else 0
            if (top > 0 || bottom > 0) {
                visitor.setSpans(start, MarkdownSpacingSpan(topSpacing = top, bottomSpacing = bottom))
            }
        }
        visitor.blockEnd(node)
    }

    private fun visitCodeBlock(visitor: MarkwonVisitor, literal: String, node: Node) {
        visitor.blockStart(node)
        val start = visitor.length()
        val code = normalizeMarkdownCodeBlock(literal)
        if (code.isNotEmpty()) {
            visitor.builder().append(code)
            val end = visitor.length()
            if (end > start) {
                visitor.setSpansForNodeOptional(node, start)
                if (hasFollowingContent(node) && style.codeBottomSpacing > 0) {
                    visitor.setSpans(start, MarkdownSpacingSpan(bottomSpacing = style.codeBottomSpacing))
                }
            }
        }
        visitor.blockEnd(node)
    }

    private fun visitList(visitor: MarkwonVisitor, node: ListBlock) {
        visitor.blockStart(node)
        val start = visitor.length()
        visitor.visitChildren(node)
        val end = visitor.length()
        if (end > start && hasFollowingContent(node) && style.listSpacing > 0) {
            visitor.setSpans(start, MarkdownSpacingSpan(bottomSpacing = style.listSpacing))
        }
        visitor.blockEnd(node)
    }

    private fun visitThematicBreak(visitor: MarkwonVisitor, node: ThematicBreak) {
        visitor.blockStart(node)
        val start = visitor.length()
        visitor.builder().append('\u00A0')
        visitor.setSpansForNodeOptional(node, start)
        val end = visitor.length()
        if (end > start && hasFollowingContent(node) && style.thematicBreakSpacing > 0) {
            visitor.setSpans(start, MarkdownSpacingSpan(bottomSpacing = style.thematicBreakSpacing))
        }
        visitor.blockEnd(node)
    }

    private fun addInlineCodePadding(visitor: MarkwonVisitor, literal: String, start: Int) {
        val padding = (style.inlineHorizontalPadding + style.inlineOuterGap).toFloat()
        if (padding <= 0f || literal.isEmpty()) return
        val firstEnd = firstClusterEnd(literal)
        val lastStart = lastClusterStart(literal)
        val builder = visitor.builder()
        val length = literal.length
        if (firstEnd == length && lastStart == 0) {
            builder.setSpan(
                MarkdownInlineCodePaddingSpan(padding, padding),
                start,
                start + length,
                Spanned.SPAN_EXCLUSIVE_EXCLUSIVE,
            )
        } else {
            builder.setSpan(
                MarkdownInlineCodePaddingSpan(padding, 0f),
                start,
                start + firstEnd,
                Spanned.SPAN_EXCLUSIVE_EXCLUSIVE,
            )
            builder.setSpan(
                MarkdownInlineCodePaddingSpan(0f, padding),
                start + lastStart,
                start + length,
                Spanned.SPAN_EXCLUSIVE_EXCLUSIVE,
            )
        }
    }

    private fun firstClusterEnd(text: String): Int {
        clusterIterator.setText(text)
        val end = clusterIterator.next()
        return if (end == BreakIterator.DONE) text.length else end
    }

    private fun lastClusterStart(text: String): Int {
        clusterIterator.setText(text)
        clusterIterator.last()
        val start = clusterIterator.previous()
        return if (start == BreakIterator.DONE) 0 else start
    }

    private fun isInTightList(node: Paragraph): Boolean {
        val listItem = node.parent as? ListItem ?: return false
        val list = listItem.parent as? ListBlock ?: return false
        return list.isTight
    }

    private companion object {
        const val INLINE_CODE_SIZE_RATIO = 0.86f
        const val CODE_BLOCK_SIZE_RATIO = 0.84f
    }
}
