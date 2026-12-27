package app.collab.ui

import org.commonmark.parser.Parser
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class MarkdownRenderingTest {
    @Test
    fun codeBlockNormalizationDropsTrailingEmptyLinesButPreservesCode() {
        val literal = "fun main() {\n    println(\"hi\")  \n}\n\n"
        assertEquals("fun main() {\n    println(\"hi\")  \n}", normalizeMarkdownCodeBlock(literal))
    }

    @Test
    fun codeBlockNormalizationKeepsInternalBlankLinesAndLeadingIndent() {
        val literal = "  first\n\n    second\n"
        assertEquals("  first\n\n    second", normalizeMarkdownCodeBlock(literal))
    }

    @Test
    fun codeBlockNormalizationHandlesCrlfAndBlankBlocks() {
        assertEquals("a\nb", normalizeMarkdownCodeBlock("a\r\nb\r\n"))
        assertEquals("", normalizeMarkdownCodeBlock("\n\n"))
        assertEquals("   ", normalizeMarkdownCodeBlock("   \n"))
        assertEquals("no trailing newline", normalizeMarkdownCodeBlock("no trailing newline"))
    }

    @Test
    fun inlineCodeBackgroundIsCenteredOnFontMetricsAtMultipleSizes() {
        val base = inlineCodeVerticalBounds(
            baseline = 100f,
            ascent = -18f,
            descent = 5f,
            verticalPadding = 3f,
        )
        assertEquals(79f, base.start, 0.001f)
        assertEquals(108f, base.endInclusive, 0.001f)

        val large = inlineCodeVerticalBounds(
            baseline = 100f,
            ascent = -27f,
            descent = 7.5f,
            verticalPadding = 3f,
        )
        assertEquals(70f, large.start, 0.001f)
        assertEquals(110.5f, large.endInclusive, 0.001f)

        val shifted = inlineCodeVerticalBounds(
            baseline = 140f,
            ascent = -18f,
            descent = 5f,
            verticalPadding = 3f,
        )
        assertEquals(40f, shifted.start - base.start, 0.001f)
        assertEquals(40f, shifted.endInclusive - base.endInclusive, 0.001f)
        assertTrue(large.endInclusive - large.start > base.endInclusive - base.start)
    }

    @Test
    fun trailingSpacingIsSkippedOnlyForTheFinalDocumentContent() {
        val document = Parser.builder().build().parse("before\n\n- one\n- two\n\nafter")
        val before = document.firstChild
        val list = before.next
        val firstItemParagraph = list.firstChild.firstChild
        val lastItemParagraph = list.lastChild.firstChild
        val after = list.next

        assertTrue("paragraph before the list has following content", hasFollowingContent(before))
        assertTrue("list before the final paragraph has following content", hasFollowingContent(list))
        assertTrue("first list item has a following sibling", hasFollowingContent(firstItemParagraph))
        assertTrue("last list item still precedes the final paragraph", hasFollowingContent(lastItemParagraph))
        assertFalse("final paragraph must not add trailing block spacing", hasFollowingContent(after))
    }
}
