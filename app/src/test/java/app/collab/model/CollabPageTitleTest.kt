package app.collab.model

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class CollabPageTitleTest {
    @Test
    fun returnsTrimmedPageTitles() {
        assertEquals("Design review", CollabPageTitle.parse("Design review"))
        assertEquals("Room #2", CollabPageTitle.parse("  Room #2  "))
        assertEquals("A \u00B7 B", CollabPageTitle.parse("A \u00B7 B"))
        assertEquals("Example - Example Site", CollabPageTitle.parse("Example - Example Site"))
    }

    @Test
    fun ignoresBlankAndPlaceholderTitles() {
        val ignored = listOf(null, "", "   ", "collab", "Collab", "WebView", "about:blank")
        for (title in ignored) {
            assertNull("Expected ignored: $title", CollabPageTitle.parse(title))
        }
    }
}
