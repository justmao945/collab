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
            listOf(
                WorkerSummary(id = "z", status = "idle"),
                WorkerSummary(id = "a", status = "running"),
                WorkerSummary(id = "m", status = "queued"),
            ),
        )
        assertEquals(listOf("z", "a", "m"), store.snapshot().map { it.id })
        assertEquals(2, store.activeCount.first())
        assertEquals("a", store.get("a")?.id)
        assertNull(store.get("missing"))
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
        store.replaceAuthoritative(listOf(fresh))

        val stale = WorkerSummary(id = "w1", status = "queued", currentActivity = "old", updatedAt = 1000)
        assertEquals(fresh, store.mergeMutation(stale))
        assertEquals(listOf(fresh), store.snapshot())
        assertEquals(1, catchUps)

        val replaySame = fresh.copy()
        assertEquals(fresh, store.mergeMutation(replaySame))
        assertEquals(1, catchUps)

        val created = WorkerSummary(id = "w2", status = "queued", updatedAt = 1500)
        assertEquals(created, store.mergeMutation(created))
        assertEquals(listOf("w1", "w2"), store.snapshot().map { it.id })
        assertEquals("insert-only mutation does not need catch-up", 1, catchUps)
    }

    @Test
    fun detailUpsertReplacesInPlaceOrAppendsAtEnd() {
        val store = WorkerSummaryStore()
        store.replaceAuthoritative(
            listOf(
                WorkerSummary(id = "w1", status = "running", currentActivity = "list"),
                WorkerSummary(id = "w2", status = "idle"),
            ),
        )
        val detail = WorkerSummary(id = "w1", status = "running", currentActivity = "detail")
        store.upsertDetail(detail)
        assertEquals(listOf("w1", "w2"), store.snapshot().map { it.id })
        assertEquals("detail", store.snapshot().first().currentActivity)

        store.upsertDetail(WorkerSummary(id = "w3", status = "queued"))
        assertEquals(listOf("w1", "w2", "w3"), store.snapshot().map { it.id })
        assertFalse(store.snapshot().isEmpty())
    }
}
