package app.omp.collab

import java.util.UUID
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class CollabEntryTest {
    @Test
    fun displayName_prefersNonBlankCustomNameThenPageTitleThenDefault() {
        val base = CollabEntry(
            id = UUID.randomUUID().toString(),
            url = "https://omp.example/session#room",
            createdAt = 42L,
        )

        assertEquals(0L, base.lastSeenAt)
        assertEquals(0L, base.lastOpenedAt)
        assertEquals("Collab", base.displayName)

        val titled = base.copy(pageTitle = "Design review")
        assertEquals("Design review", titled.displayName)

        val custom = titled.copy(customName = "My room")
        assertEquals("My room", custom.displayName)

        assertEquals("Design review", titled.copy(customName = "   ").displayName)
        assertEquals("Collab", base.copy(pageTitle = "  ").displayName)
    }

    @Test
    fun currentEntry_resolvesOnlyMatchingId() {
        val first = CollabEntry(id = "first", url = "https://omp.example/#a", createdAt = 1L)
        val second = CollabEntry(id = "second", url = "https://omp.example/#b", createdAt = 2L)
        val state = CollabUiState(entries = listOf(first, second), currentEntryId = "second")

        assertEquals(second, state.currentEntry)
        assertNull(state.copy(currentEntryId = "missing").currentEntry)
        assertNull(state.copy(currentEntryId = null).currentEntry)
        assertTrue(CollabUiState().entries.isEmpty())
        assertTrue(CollabUiState().loading)
        assertFalse(state.copy(loading = false).loading)
    }
}
