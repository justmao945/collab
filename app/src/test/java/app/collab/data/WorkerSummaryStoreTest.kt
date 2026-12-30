package app.collab.data

import app.collab.model.WorkerSummary
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class WorkerSummaryStoreTest {
    @Test
    fun authoritativeOrderAndActiveCountFollowSummaryStatuses() = runTest {
        val store = WorkerSummaryStore()
        store.replaceAuthoritative(
            "node-1",
            listOf(
                WorkerSummary(id = "z", status = "idle"),
                WorkerSummary(id = "a", status = "running"),
                WorkerSummary(id = "m", status = "queued"),
            ),
        )
        assertEquals(listOf("z", "a", "m"), store.snapshot("node-1").map { it.id })
        assertEquals(listOf("z", "a", "m"), store.snapshot().map { it.id })
        assertEquals(2, store.activeCount.first())
        assertEquals("a", store.get("a", "node-1")?.id)
        assertNull(store.get("missing"))
        assertEquals("node-1", store.nodeIdFor("a"))
        store.clear()
        assertTrue(store.snapshot().isEmpty())
        assertEquals(0, store.activeCount.first())
    }

    @Test
    fun mutationMergeInsertsOnlyMissingAndNeverOverwritesNewerListState() {
        val store = WorkerSummaryStore()
        var catchUps = 0
        store.requestCatchUpCallback = { catchUps++ }
        val fresh = WorkerSummary(id = "w1", status = "running", currentActivity = "newer", updatedAt = 2000)
        store.replaceAuthoritative("node-1", listOf(fresh))

        val stale = WorkerSummary(id = "w1", status = "queued", currentActivity = "old", updatedAt = 1000)
        assertEquals(fresh, store.mergeMutation("node-1", stale))
        assertEquals(listOf(fresh), store.snapshot("node-1"))
        assertEquals(1, catchUps)

        val replaySame = fresh.copy()
        assertEquals(fresh, store.mergeMutation("node-1", replaySame))
        assertEquals(1, catchUps)

        val created = WorkerSummary(id = "w2", status = "queued", updatedAt = 1500)
        assertEquals(created, store.mergeMutation("node-1", created))
        assertEquals(listOf("w1", "w2"), store.snapshot("node-1").map { it.id })
        assertEquals("insert-only mutation does not need catch-up", 1, catchUps)
    }

    @Test
    fun observedMergeProtectsTerminalAndPrefersNewerTimestamp() {
        val store = WorkerSummaryStore()
        val terminal = WorkerSummary(id = "w1", status = "failed", updatedAt = 100)
        store.replaceAuthoritative("node-1", listOf(terminal))
        val staleActive = WorkerSummary(id = "w1", status = "running", updatedAt = 9999)
        assertEquals(terminal, store.mergeObserved("node-1", staleActive))
        assertEquals(terminal, store.get("w1", "node-1"))

        val active = WorkerSummary(id = "w1", status = "running", updatedAt = 5000)
        store.replaceAuthoritative("node-1", listOf(active))
        val directTerminal = WorkerSummary(id = "w1", status = "idle", updatedAt = 1000)
        assertEquals(directTerminal, store.mergeObserved("node-1", directTerminal))
        assertEquals(directTerminal, store.get("w1", "node-1"))

        val newerActive = WorkerSummary(id = "w1", status = "queued", updatedAt = 6000)
        assertEquals(
            "terminal must not regress to newer-timestamped active",
            directTerminal,
            store.mergeObserved("node-1", newerActive),
        )
        assertEquals(directTerminal, store.get("w1", "node-1"))

        val active2 = WorkerSummary(id = "w2", status = "running", updatedAt = 5000)
        store.mergeObserved("node-1", active2)
        val newerActive2 = WorkerSummary(id = "w2", status = "queued", updatedAt = 6000)
        assertEquals(newerActive2, store.mergeObserved("node-1", newerActive2))
        val olderActive = WorkerSummary(id = "w2", status = "running", updatedAt = 5500)
        assertEquals(newerActive2, store.mergeObserved("node-1", olderActive))
        val newerTerminal = WorkerSummary(id = "w2", status = "failed", updatedAt = 7000)
        assertEquals(newerTerminal, store.mergeObserved("node-1", newerTerminal))
        val olderTerminal = WorkerSummary(id = "w2", status = "idle", updatedAt = 6500)
        assertEquals(newerTerminal, store.mergeObserved("node-1", olderTerminal))
        assertEquals(listOf(directTerminal, newerTerminal), store.snapshot("node-1"))
    }

    @Test
    fun detailUpsertReplacesInPlaceOrAppendsAtEnd() {
        val store = WorkerSummaryStore()
        store.replaceAuthoritative(
            "node-1",
            listOf(
                WorkerSummary(id = "w1", status = "running", currentActivity = "list"),
                WorkerSummary(id = "w2", status = "idle"),
            ),
        )
        val detail = WorkerSummary(id = "w1", status = "running", currentActivity = "detail")
        store.upsertDetail("node-1", detail)
        assertEquals(listOf("w1", "w2"), store.snapshot("node-1").map { it.id })
        assertEquals("detail", store.snapshot("node-1").first().currentActivity)

        store.upsertDetail("node-1", WorkerSummary(id = "w3", status = "queued"))
        assertEquals(listOf("w1", "w2", "w3"), store.snapshot("node-1").map { it.id })
        assertFalse(store.snapshot("node-1").isEmpty())
    }

    @Test
    fun perNodePollsAndVersionsNeverClobberAnotherNode() {
        val store = WorkerSummaryStore()
        val node1Version = store.mutationVersion("node-1")
        val node2Version = store.mutationVersion("node-2")
        assertTrue(store.replaceAuthoritativeIfUnchanged("node-1", listOf(WorkerSummary(id = "a", status = "running")), node1Version))
        assertTrue(store.replaceAuthoritativeIfUnchanged("node-2", listOf(WorkerSummary(id = "b", status = "idle")), node2Version))
        assertEquals(listOf("a"), store.snapshot("node-1").map { it.id })
        assertEquals(listOf("b"), store.snapshot("node-2").map { it.id })
        assertEquals(listOf("a", "b"), store.snapshot().map { it.id })
        assertEquals("node-1", store.nodeIdFor("a"))
        assertEquals("node-2", store.nodeIdFor("b"))

        // A local mutation on node-2 rejects only node-2's stale poll; node-1 is unaffected.
        val staleNode2 = node2Version
        val node1Before = store.mutationVersion("node-1")
        store.mergeMutation("node-2", WorkerSummary(id = "b2", status = "queued"))
        assertFalse(store.replaceAuthoritativeIfUnchanged("node-2", emptyList(), staleNode2))
        assertEquals(listOf("a", "b", "b2"), store.snapshot().map { it.id })
        assertTrue(store.replaceAuthoritativeIfUnchanged("node-1", listOf(WorkerSummary(id = "a", status = "idle")), node1Before))
        assertEquals(listOf("b", "b2"), store.snapshot("node-2").map { it.id })

        store.clearNode("node-1")
        assertTrue(store.snapshot("node-1").isEmpty())
        assertEquals(listOf("b", "b2"), store.snapshot("node-2").map { it.id })
        assertEquals(listOf("b", "b2"), store.snapshot().map { it.id })
    }
}
