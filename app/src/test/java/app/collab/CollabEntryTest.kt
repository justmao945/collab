package app.collab

import java.util.UUID
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class CollabEntryTest {
    @Test
    fun displayName_prefersNonBlankCustomNameThenPageTitleThenNull() {
        val base = CollabEntry(
            id = UUID.randomUUID().toString(),
            url = "https://example.com/session#room",
            createdAt = 42L,
        )

        assertEquals(0L, base.lastSeenAt)
        assertEquals(0L, base.lastOpenedAt)
        assertNull(base.displayName)

        val titled = base.copy(pageTitle = "Design review")
        assertEquals("Design review", titled.displayName)

        val custom = titled.copy(customName = "My room")
        assertEquals("My room", custom.displayName)

        assertEquals("Design review", titled.copy(customName = "   ").displayName)
        assertNull(base.copy(customName = "   ", pageTitle = "  ").displayName)
    }

    @Test
    fun currentEntry_resolvesOnlyMatchingId() {
        val first = CollabEntry(id = "first", url = "https://example.com/#a", createdAt = 1L)
        val second = CollabEntry(id = "second", url = "https://example.com/#b", createdAt = 2L)
        val state = CollabUiState(entries = listOf(first, second), currentEntryId = "second")

        assertEquals(second, state.currentEntry)
        assertNull(state.copy(currentEntryId = "missing").currentEntry)
        assertNull(state.copy(currentEntryId = null).currentEntry)
        assertTrue(CollabUiState().entries.isEmpty())
        assertTrue(CollabUiState().loading)
        assertFalse(state.copy(loading = false).loading)
    }
}
