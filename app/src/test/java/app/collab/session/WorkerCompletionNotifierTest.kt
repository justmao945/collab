package app.collab.session

import app.collab.model.WorkerSummary
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class WorkerCompletionNotifierTest {
    private class FakeDedupeStore : NotificationDedupeStore {
        val claimed = mutableSetOf<String>()
        override suspend fun claim(key: String): Boolean = claimed.add(key)
    }

    private fun worker(id: String = "w1", status: String = "completed", turn: Int = 1) =
        WorkerSummary(id = id, name = "Builder", status = status, turn = turn)

    @Test
    fun sameWorkerCompletionIsNotifiedOnlyOnce() = runTest {
        val posted = mutableListOf<String>()
        val notifier = WorkerCompletionNotifier(FakeDedupeStore()) { posted += it.id }

        assertTrue(notifier.notifyCompleted(worker()))
        assertFalse(notifier.notifyCompleted(worker()))
        assertEquals(listOf("w1"), posted)
    }

    @Test
    fun differentWorkerOrTurnOrTerminalStatusIsNotifiedSeparately() = runTest {
        val posted = mutableListOf<String>()
        val notifier = WorkerCompletionNotifier(FakeDedupeStore()) { posted += it.id }

        assertTrue(notifier.notifyCompleted(worker(id = "w1")))
        assertTrue(notifier.notifyCompleted(worker(id = "w2")))
        assertTrue(notifier.notifyCompleted(worker(id = "w1", turn = 2)))
        assertTrue(notifier.notifyCompleted(worker(id = "w1", status = "failed")))
        assertEquals(listOf("w1", "w2", "w1", "w1"), posted)
    }

    @Test
    fun blankWorkerIdIsNeverNotified() = runTest {
        val posted = mutableListOf<String>()
        val notifier = WorkerCompletionNotifier(FakeDedupeStore()) { posted += it.id }
        assertFalse(notifier.notifyCompleted(worker(id = " ")))
        assertTrue(posted.isEmpty())
    }
}
