package app.collab.data

import app.collab.FakeDocumentDao
import app.collab.FakeTodoDao
import app.collab.InlineTestRunner
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class DocumentTodoStoreTest {
    @Test
    fun documentCreateUpdateVersionHistoryConflictDelete() = runTest {
        var now = 100L
        val dao = FakeDocumentDao()
        val store = DocumentStore(dao, InlineTestRunner, clock = { now })

        assertTrue(runCatching { store.create("  ", "content") }.exceptionOrNull() is IllegalArgumentException)
        assertTrue(
            runCatching {
                store.create("Plan", "x".repeat(DocumentStore.MAX_CONTENT_LENGTH + 1))
            }.exceptionOrNull() is IllegalArgumentException,
        )
        val created = store.create("Plan", "# One")
        assertEquals(1, created.version)
        assertEquals("Plan", created.title)
        assertEquals(100L, created.createdAt)
        assertEquals(listOf(1), store.versions(created.id).map { it.version })

        now = 200L
        val updated = store.update(created.id, "Plan", "# Two", expectedVersion = 1)
        assertEquals(2, updated.version)
        assertEquals("# Two", updated.content)
        assertEquals(200L, updated.updatedAt)
        assertEquals(listOf(2, 1), store.versions(created.id).map { it.version })
        assertEquals("# One", store.versions(created.id).last().content)

        val conflict = runCatching {
            store.update(created.id, "Stale", "stale content", expectedVersion = 1)
        }.exceptionOrNull()
        assertTrue(conflict is DocumentConflictException)
        assertEquals(2, (conflict as DocumentConflictException).currentVersion)
        val afterConflict = store.get(created.id)!!
        assertEquals("# Two", afterConflict.content)
        assertEquals(2, afterConflict.version)

        assertTrue(
            runCatching { store.update("missing", "X", "Y", expectedVersion = 1) }
                .exceptionOrNull() is DocumentNotFoundException,
        )
        assertTrue(
            runCatching {
                store.update(
                    created.id,
                    "Plan",
                    "x".repeat(DocumentStore.MAX_CONTENT_LENGTH + 1),
                    2,
                )
            }.exceptionOrNull() is IllegalArgumentException,
        )
        assertEquals(listOf(created.id), store.list().map { it.id })

        assertTrue(store.delete(created.id))
        assertNull(store.get(created.id))
        assertTrue(store.versions(created.id).isEmpty())
        assertFalse(store.delete(created.id))
    }

    @Test
    fun documentsReadCapsAndLatestFirstOrdering() = runTest {
        var now = 1L
        val store = DocumentStore(FakeDocumentDao(), InlineTestRunner, clock = { now++ })
        val first = store.create("First", "a".repeat(20_000))
        val second = store.create("Second", "b")
        assertEquals(listOf(second.id, first.id), store.list().map { it.id })
        assertEquals(20_000, store.get(first.id)!!.content.length)
        assertEquals(8_000, DocumentStore.READ_DEFAULT_LIMIT)
        assertEquals(16_000, DocumentStore.READ_MAX_LIMIT)
    }

    @Test
    fun todoListIsGlobalPersistentAndOrderedByCreation() = runTest {
        var now = 10L
        val dao = FakeTodoDao()
        val store = TodoStore(dao, clock = { now })
        val first = store.add("  First item  ")
        now = 20L
        val second = store.add("Second item")
        now = 30L
        assertEquals("First item", first.text)
        assertFalse(first.done)
        assertEquals(listOf(first.id, second.id), store.list().map { it.id })

        val toggled = store.update(first.id, done = true)!!
        assertTrue(toggled.done)
        assertEquals(30L, toggled.updatedAt)
        val renamed = store.update(second.id, text = "Renamed")!!
        assertEquals("Renamed", renamed.text)

        assertEquals(listOf(first.id, second.id), store.list().map { it.id })
        assertNull(store.update("missing", text = "x"))
        assertTrue(store.delete(second.id))
        assertFalse(store.delete(second.id))
        assertEquals(listOf(first.id), store.list().map { it.id })

        assertTrue(runCatching { store.add("   ") }.exceptionOrNull() is IllegalArgumentException)
        assertTrue(
            runCatching { store.add("x".repeat(TodoStore.MAX_TEXT_LENGTH + 1)) }
                .exceptionOrNull() is IllegalArgumentException,
        )
    }
}
