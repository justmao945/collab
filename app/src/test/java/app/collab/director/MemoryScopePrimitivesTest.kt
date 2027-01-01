package app.collab.director

import app.collab.FakeMemoryDao
import app.collab.FakeSettingsDao
import app.collab.data.MemoryStore
import app.collab.data.SettingsStore
import app.collab.storage.JvmAesGcmCipher
import app.collab.storage.SecretBox
import javax.crypto.KeyGenerator
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class MemoryScopePrimitivesTest {
    private fun settings(dao: FakeSettingsDao = FakeSettingsDao()): SettingsStore = SettingsStore(
        dao,
        SecretBox(JvmAesGcmCipher(KeyGenerator.getInstance("AES").apply { init(256) }.generateKey())),
    )

    @Test
    fun scopeCountsAndPaginationAreDeterministic() = runBlocking {
        var now = 1_000L
        val store = MemoryStore(FakeMemoryDao(), settings(), { now })
        store.write("low-old", "value", null, importance = 1)
        now = 2_000L
        store.write("high-old", "value", null, importance = 5)
        now = 3_000L
        store.write("high-new", "value", null, importance = 5)
        now = 4_000L
        store.write("a-project", "value", "proj-a", importance = 5)
        now = 5_000L
        store.write("b-project", "value", "proj-a", importance = 5)

        assertEquals(mapOf("global" to 3, "proj-a" to 2), store.scopeCounts())
        assertEquals(
            listOf("high-new", "high-old"),
            store.pageInScope(null, offset = 0, limit = 2).map { it.key },
        )
        assertEquals(
            listOf("low-old"),
            store.pageInScope(null, offset = 2, limit = 2).map { it.key },
        )
        assertEquals(
            "offset and limit are coerced into valid bounds",
            listOf("high-new"),
            store.pageInScope(null, offset = -5, limit = 0).map { it.key },
        )
        assertEquals(
            listOf("b-project", "a-project"),
            store.pageInScope("proj-a", offset = 0, limit = 50).map { it.key },
        )
        assertTrue(store.pageInScope("missing-scope").isEmpty())
    }

    @Test
    fun searchInScopeIsStrictlyIsolatedByScope() = runBlocking {
        val store = MemoryStore(FakeMemoryDao(), settings(), { 10_000L })
        store.write("shared-key", "Alpha global fact", null)
        store.write("shared-key", "alpha project fact", "proj-a")
        store.write("other", "beta project fact", "proj-a")
        store.write("shared-key", "alpha other fact", "proj-b")

        val globalHits = store.searchInScope(null, "ALPHA")
        assertEquals(listOf("shared-key"), globalHits.map { it.key })
        assertEquals("Alpha global fact", globalHits.single().value)

        val projectHits = store.searchInScope("proj-a", "alpha")
        assertEquals(listOf("shared-key"), projectHits.map { it.key })
        assertEquals("alpha project fact", projectHits.single().value)

        assertEquals(listOf("other"), store.searchInScope("proj-a", "beta").map { it.key })
        assertTrue("project search must not return global rows", store.searchInScope("proj-a", "global").isEmpty())
        assertTrue("global search must not return project rows", store.searchInScope(null, "project").isEmpty())
        assertTrue(store.searchInScope(null, "   ").isEmpty())
        assertEquals(1, store.searchInScope("proj-a", "fact", limit = 1).size)
        assertEquals(1, store.searchInScope("proj-a", "fact", limit = 0).size)
    }

    @Test
    fun mergeInScopePreservesMetadataAndNeverTouchesOtherScopes() = runBlocking {
        var now = 1_000L
        val store = MemoryStore(FakeMemoryDao(), settings(), { now })
        store.write("first", "alpha first", "proj-a", kind = "preference", importance = 2, tags = listOf("t1"))
        now = 2_000L
        store.write("second", "beta second", "proj-a", kind = "constraint", importance = 4, tags = listOf("t2", "t1"))
        store.write("first", "global first", null, importance = 1)
        now = 3_000L
        val hits = store.search("alpha", projectId = "proj-a")
        assertEquals(listOf("first"), hits.entries.map { it.entry.key })

        now = 4_000L
        val merged = store.mergeInScope("proj-a", listOf("first", "second"), "first", "merged value")
        assertTrue(merged.success)
        assertEquals("first", merged.mergedKey)
        assertEquals(listOf("second"), merged.removedKeys)
        assertEquals(2, merged.sources)
        val entry = store.snapshot().projects.getValue("proj-a").first { it.key == "first" }
        assertEquals("merged value", entry.value)
        assertEquals(4, entry.importance)
        assertEquals("constraint", entry.kind)
        assertEquals(setOf("t1", "t2"), entry.tags.toSet())
        assertEquals(1_000L, entry.createdAt)
        assertEquals(1, entry.useCount)
        assertEquals(3_000L, entry.lastUsedAt)
        assertEquals(0.95, entry.confidence, 0.0001)
        assertEquals(MemoryStore.SOURCE_MANUAL, entry.source)
        assertEquals(4_000L, entry.updatedAt)
        assertFalse(store.snapshot().projects.getValue("proj-a").any { it.key == "second" })
        assertEquals("global first", store.snapshot().global.first { it.key == "first" }.value)

        val renamed = store.mergeInScope("proj-a", listOf("first"), "renamed", "renamed value")
        assertTrue(renamed.success)
        assertEquals("renamed", renamed.mergedKey)
        assertEquals(listOf("first"), renamed.removedKeys)
        val projectEntries = store.snapshot().projects.getValue("proj-a")
        assertTrue(projectEntries.none { it.key == "first" })
        assertEquals("renamed value", projectEntries.first { it.key == "renamed" }.value)
        assertEquals(1_000L, projectEntries.first { it.key == "renamed" }.createdAt)

        val overridden = store.mergeInScope(
            "proj-a",
            listOf("renamed"),
            "renamed",
            "updated value",
            kind = "decision",
            importance = 5,
        )
        assertTrue(overridden.success)
        assertEquals(emptyList<String>(), overridden.removedKeys)
        val updated = store.snapshot().projects.getValue("proj-a").first { it.key == "renamed" }
        assertEquals("decision", updated.kind)
        assertEquals(5, updated.importance)
        assertEquals("global first", store.snapshot().global.first { it.key == "first" }.value)
    }

    @Test
    fun mergeInScopeIsAtomicWhenSourceMissingOrInvalid() = runBlocking {
        val store = MemoryStore(FakeMemoryDao(), settings(), { 10_000L })
        store.write("a", "value a", "proj-a")
        store.write("b", "value b", "proj-a")
        val before = store.snapshot()
        val cases = listOf(
            store.mergeInScope("proj-a", emptyList(), "a", "v"),
            store.mergeInScope("proj-a", listOf("a", "missing"), "a", "v"),
            store.mergeInScope("proj-a", listOf("a"), "a", "token=secret"),
            store.mergeInScope("proj-a", listOf("a"), "a", "v", importance = 9),
            store.mergeInScope("proj-a", listOf("a"), "a", "v", kind = "unknown"),
            store.mergeInScope("proj-b", listOf("a"), "c", "v"),
        )
        for (result in cases) {
            assertFalse(result.success)
            assertEquals(before, store.snapshot())
        }
    }

    @Test
    fun getInScopeNormalizesKeyAndIsolatesScopes() = runBlocking {
        val store = MemoryStore(FakeMemoryDao(), settings(), { 10_000L })
        store.write("shared", "global value", null)
        store.write("shared", "project value", "proj-a")
        assertEquals("project value", store.getInScope("proj-a", " SHARED ")?.value)
        assertEquals("global value", store.getInScope(null, "shared")?.value)
        assertEquals(null, store.getInScope("proj-a", "missing"))
        assertEquals(null, store.getInScope("proj-b", "shared"))
        assertEquals(null, store.getInScope(null, "   "))
    }

    @Test
    fun forgetInScopeDeletesOnlyNormalizedKeysInThatScope() = runBlocking {
        val store = MemoryStore(FakeMemoryDao(), settings(), { 10_000L })
        store.write("x", "global x", null)
        store.write("X", "project x", "proj-a")
        store.write("keep", "project keep", "proj-a")

        val deleted = store.forgetInScope("proj-a", listOf(" X ", "missing", "x"))
        assertEquals(listOf("x"), deleted)
        val project = store.snapshot().projects.getValue("proj-a")
        assertEquals(listOf("keep"), project.map { it.key })
        assertEquals("global x", store.snapshot().global.first { it.key == "x" }.value)

        assertEquals(listOf("x"), store.forgetInScope(null, listOf("x")))
        assertTrue(store.snapshot().global.isEmpty())
        assertEquals("project entry stays", listOf("keep"), store.snapshot().projects.getValue("proj-a").map { it.key })
    }
}
