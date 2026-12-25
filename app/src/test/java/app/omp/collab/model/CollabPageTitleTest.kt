package app.omp.collab.model

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class CollabPageTitleTest {
    @Test
    fun parsesOnlyNonEmptyTitlesWithCollabSuffix() {
        assertEquals("Design review", CollabPageTitle.parse("Design review \u00B7 omp collab"))
        assertEquals("Room #2", CollabPageTitle.parse("  Room #2 \u00B7 omp collab  "))
        assertEquals("A \u00B7 B", CollabPageTitle.parse("A \u00B7 B \u00B7 omp collab"))

        val ignored = listOf(
            null,
            "",
            "   ",
            "omp collab",
            "Design review",
            "Design review \u00B7 other app",
            "Design review - omp collab",
            " \u00B7 omp collab",
            "omp collab \u00B7 omp collab",
            "Collab \u00B7 omp collab",
            "WebView",
            "about:blank",
        )
        for (title in ignored) {
            assertNull("Expected ignored: $title", CollabPageTitle.parse(title))
        }
    }
}
