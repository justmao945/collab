package app.collab.director

import app.collab.InlineTestRunner
import app.collab.data.ContextCorruptionException
import app.collab.data.ContextStore
import app.collab.data.decodeContextCheckpoint
import app.collab.db.ContextCheckpointEntity
import app.collab.db.ContextDao
import app.collab.db.ContextEventEntity
import app.collab.model.ModelMessage
import app.collab.model.ModelToolCall
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

class ContextStoreAppendCacheTest {
    @Test
    fun coldCacheDecodesOnceAndSaveClearReloadMaintainCheckpointAndTailDuplicates() = runTest {
        val dao = CountingContextDao(
            checkpoint(listOf(ModelMessage(localId = "cp1", role = "user", content = "checkpoint"))),
        )
        var decodes = 0
        val store = ContextStore(
            dao = dao,
            transactions = InlineTestRunner,
            decodeCheckpoint = { json ->
                decodes++
                decodeContextCheckpoint(json)
            },
            clock = { 1000L },
        )

        // Cold cache: first append decodes once; later appends use cached checkpoint localIds only.
        assertTrue(store.append(message("tail1")))
        assertTrue(store.append(message("tail2")))
        assertEquals(1, decodes)
        assertEquals(1, dao.checkpointReads)

        // Checkpoint duplicate is rejected from the cache; tail duplicate still relies on the DB guard.
        assertFalse(store.append(message("cp1")))
        assertFalse(store.append(message("tail1")))
        assertEquals(1, decodes)
        assertEquals(1, dao.checkpointReads)
        assertEquals(2, dao.getEvents().size)

        // Saving a checkpoint rebuilds the cache from the new checkpoint without JSON decoding.
        store.saveCheckpoint(
            messages = listOf(ModelMessage(localId = "fresh", role = "user", content = "fresh")),
            digest = null,
            lastPromptTokens = 5,
        )
        assertEquals(0, dao.getEvents().size)
        assertEquals(1, decodes)
        assertFalse(store.append(message("fresh")))
        assertTrue(store.append(message("tail3")))
        assertEquals(1, decodes)

        // load() always decodes the checkpoint, refreshes the cache, and keeps tail reads intact.
        val loaded = store.load()
        assertEquals(listOf("fresh", "tail3"), loaded.messages.map { it.localId })
        assertEquals(2, decodes)
        assertEquals(2, dao.checkpointReads)
        assertTrue(store.append(message("tail4")))
        assertEquals(2, decodes)

        // clear() resets the cache; previously checkpointed ids are allowed again and tail uniqueness remains.
        store.clear()
        assertEquals(2, decodes)
        assertTrue(store.append(message("fresh")))
        assertFalse(store.append(message("fresh")))
        assertEquals(2, decodes)
        assertEquals(1, dao.getEvents().size)

        // A fresh store (process reload) starts cold and decodes its checkpoint once.
        val reopened = ContextStore(
            dao = dao,
            transactions = InlineTestRunner,
            decodeCheckpoint = { json ->
                decodes++
                decodeContextCheckpoint(json)
            },
            clock = { 2000L },
        )
        assertTrue(reopened.append(message("reopenedTail")))
        assertEquals(3, decodes)
        assertEquals(3, dao.checkpointReads)
        assertEquals(2, dao.getEvents().size)
    }

    @Test
    fun repairedCheckpointRefreshesCachedLocalIdsWithoutExtraDecode() = runTest {
        val assistant = ModelMessage(
            localId = "a1",
            role = "assistant",
            content = null,
            toolCalls = listOf(ModelToolCall("c1", "project_list", "{}")),
        )
        val dao = CountingContextDao(checkpoint(listOf(assistant)))
        var decodes = 0
        val store = ContextStore(
            dao = dao,
            transactions = InlineTestRunner,
            decodeCheckpoint = { json ->
                decodes++
                decodeContextCheckpoint(json)
            },
            clock = { 1000L },
        )

        val repaired = store.loadRepairedAndPersist()
        assertEquals(1, decodes)
        val synthetic = repaired.messages.single { it.role == "tool" }
        assertEquals("repair:a1:c1", synthetic.localId)
        assertEquals(0, dao.getEvents().size)

        assertFalse("repaired checkpoint localId must be in the refreshed cache", store.append(message("repair:a1:c1")))
        assertTrue(store.append(message("nextTail")))
        assertEquals(1, decodes)
        assertEquals(1, dao.getEvents().size)
    }

    @Test
    fun corruptCheckpointStillThrowsOnColdAppendAndRepeatedLoadNeverHiddenByCache() = runTest {
        val badJson = """[{"role":"user","content":"""
        val dao = CountingContextDao(
            ContextCheckpointEntity(
                id = 1,
                messagesJson = badJson,
                digest = "keep",
                lastPromptTokens = 12,
                updatedAt = 1,
            ),
        )
        var decodes = 0
        val store = ContextStore(
            dao = dao,
            transactions = InlineTestRunner,
            decodeCheckpoint = { json ->
                decodes++
                decodeContextCheckpoint(json)
            },
            clock = { 1000L },
        )

        expectCorruption { store.append(message("tail")) }
        assertEquals("cold append must decode and throw", 1, decodes)
        expectCorruption { store.append(message("tail-2")) }
        assertEquals("failed decode must not populate a cache", 2, decodes)
        expectCorruption { store.load() }
        assertEquals(3, decodes)
        expectCorruption { store.loadRepairedAndPersist() }
        assertEquals(4, decodes)

        assertTrue(dao.getEvents().isEmpty())
        assertEquals(badJson, dao.getCheckpoint()!!.messagesJson)
        assertEquals("keep", dao.getCheckpoint()!!.digest)
        assertEquals(12L, dao.getCheckpoint()!!.lastPromptTokens)
    }

    private suspend fun expectCorruption(block: suspend () -> Unit) {
        val error = runCatching { block() }.exceptionOrNull()
        assertNotNull("expected ContextCorruptionException", error)
        if (error !is ContextCorruptionException) fail("expected corruption, got $error")
    }

    private fun message(localId: String) = ModelMessage(
        localId = localId,
        role = "user",
        content = localId,
        createdAt = 1,
    )

    private fun checkpoint(messages: List<ModelMessage>) = ContextCheckpointEntity(
        id = 1,
        messagesJson = "[" + messages.joinToString(",") { ModelMessageCodec.encode(it) } + "]",
        digest = null,
        lastPromptTokens = 0,
        updatedAt = 1,
    )

    private class CountingContextDao(initial: ContextCheckpointEntity?) : ContextDao {
        private var checkpoint: ContextCheckpointEntity? = initial
        private val events = mutableListOf<ContextEventEntity>()
        private var nextSeq = 1L
        var checkpointReads = 0
            private set

        override suspend fun getCheckpoint(): ContextCheckpointEntity? {
            checkpointReads++
            return checkpoint
        }

        override suspend fun putCheckpoint(checkpoint: ContextCheckpointEntity) {
            this.checkpoint = checkpoint
        }

        override suspend fun getEvents(): List<ContextEventEntity> = events.sortedBy { it.seq }

        override suspend fun insertEvent(event: ContextEventEntity): Long {
            if (event.localId != null && events.any { it.localId == event.localId }) return -1L
            val stored = event.copy(seq = nextSeq++)
            events += stored
            return stored.seq
        }

        override suspend fun deleteEventsUpTo(seq: Long) {
            events.removeAll { it.seq <= seq }
        }

        override suspend fun deleteAllEvents() {
            events.clear()
        }
    }
}
