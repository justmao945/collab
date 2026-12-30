package app.collab.director

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class NodeSelectionConfirmationTest {
    private val candidates = listOf(
        NodeTaskCandidate("node-1", "Studio", "p1", "App", "task", "Task"),
        NodeTaskCandidate("node-2", "Laptop", "p1", "App", "task", "Task"),
    )

    @Test
    fun selectionPublishesPendingRequestAndResolvesChosenNode() = runTest {
        val coordinator = NodeSelectionConfirmationCoordinator()
        val answer = async { coordinator.request(candidates) }
        val request = awaitPending(coordinator)
        assertEquals(candidates, request.candidates)
        assertFalse("unknown node must not resolve", coordinator.select(request.id, "node-unknown"))
        assertTrue(coordinator.select(request.id, "node-2"))
        assertEquals(NodeSelectionDecision.Selected("node-2"), answer.await())
        assertNull(coordinator.pending.value)
        assertFalse("stale request id cannot resolve twice", coordinator.select(request.id, "node-2"))
    }

    @Test
    fun dismissalResolvesDismissedAndClearsPending() = runTest {
        val coordinator = NodeSelectionConfirmationCoordinator()
        val answer = async { coordinator.request(candidates) }
        val request = awaitPending(coordinator)
        assertTrue(coordinator.dismiss(request.id))
        assertEquals(NodeSelectionDecision.Dismissed, answer.await())
        assertNull(coordinator.pending.value)
        assertFalse(coordinator.dismiss(request.id))
    }

    @Test
    fun newerRequestCancelsPreviousAndFinallyClearsOnlyItself() = runTest {
        val coordinator = NodeSelectionConfirmationCoordinator()
        val firstJob = async {
            try {
                coordinator.request(candidates)
                false
            } catch (_: CancellationException) {
                true
            }
        }
        val firstRequest = awaitPending(coordinator)
        assertNotNullRequest(firstRequest)

        val secondJob = async { coordinator.request(candidates.take(1)) }
        val secondRequest = withTimeout(2_000) {
            while (coordinator.pending.value == null || coordinator.pending.value?.id == firstRequest.id) {
                delay(5)
            }
            coordinator.pending.value!!
        }
        assertTrue(secondRequest.id != firstRequest.id)
        assertTrue("older request must be cancelled", firstJob.await())
        assertTrue(coordinator.select(secondRequest.id, "node-1"))
        assertEquals(NodeSelectionDecision.Selected("node-1"), secondJob.await())
        assertNull(coordinator.pending.value)
    }

    @Test
    fun clearCancelsActiveRequestAndClearsPending() = runTest {
        val coordinator = NodeSelectionConfirmationCoordinator()
        val answer = async { coordinator.request(candidates) }
        val request = awaitPending(coordinator)
        assertNotNullRequest(request)
        coordinator.clear()
        assertTrue(runCatching { answer.await() }.isFailure)
        assertNull(coordinator.pending.value)
    }

    private suspend fun awaitPending(coordinator: NodeSelectionConfirmationCoordinator): PendingNodeSelectionRequest =
        withTimeout(2_000) {
            while (coordinator.pending.value == null) delay(5)
            coordinator.pending.value!!
        }

    private fun assertNotNullRequest(request: PendingNodeSelectionRequest) {
        assertTrue(request.id.isNotBlank())
    }
}
