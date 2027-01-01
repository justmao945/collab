package app.collab.model

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class TaskProgressLogicTest {
    @Test
    fun noActiveWorkersKeepsRingHidden() {
        val tracker = WorkerTaskProgressTracker()
        val progress = tracker.update(emptySet(), emptySet())
        assertEquals(TaskProgressState.INACTIVE, progress.state)
        assertFalse(progress.showRing)
        assertNull(progress.percent)
        assertFalse(progress.active)

        val repeated = tracker.update(emptySet(), setOf("node:worker-1"))
        assertEquals(TaskProgressState.INACTIVE, repeated.state)
        assertFalse(repeated.showRing)
        assertNull(repeated.percent)
    }

    @Test
    fun batchProgressAdvancesFromRunningThroughTerminalToComplete() {
        val tracker = WorkerTaskProgressTracker()
        val first = tracker.update(
            activeKeys = setOf("node:a", "node:b"),
            visibleKeys = setOf("node:a", "node:b"),
        )
        assertEquals(TaskProgressState.DETERMINATE, first.state)
        assertEquals(0, first.completed)
        assertEquals(2, first.total)
        assertEquals(0, first.percent)
        assertTrue(first.active)
        assertTrue(first.showRing)

        val half = tracker.update(
            activeKeys = setOf("node:b"),
            visibleKeys = setOf("node:a", "node:b"),
        )
        assertEquals(TaskProgressState.DETERMINATE, half.state)
        assertEquals(1, half.completed)
        assertEquals(2, half.total)
        assertEquals(50, half.percent)
        assertTrue(half.active)

        val complete = tracker.update(
            activeKeys = emptySet(),
            visibleKeys = setOf("node:a", "node:b"),
        )
        assertEquals(TaskProgressState.COMPLETE, complete.state)
        assertEquals(2, complete.completed)
        assertEquals(2, complete.total)
        assertEquals(100, complete.percent)
        assertFalse(complete.active)
        assertTrue(complete.showRing)
    }

    @Test
    fun completedBatchStartsFreshBatchForNewWorkers() {
        val tracker = WorkerTaskProgressTracker()
        tracker.update(setOf("node:a", "node:b"), setOf("node:a", "node:b"))
        val complete = tracker.update(emptySet(), setOf("node:a", "node:b"))
        assertEquals(TaskProgressState.COMPLETE, complete.state)

        val next = tracker.update(
            activeKeys = setOf("node:c", "node:d", "node:e"),
            visibleKeys = setOf("node:a", "node:b", "node:c", "node:d", "node:e"),
        )
        assertEquals(TaskProgressState.DETERMINATE, next.state)
        assertEquals(0, next.completed)
        assertEquals(3, next.total)
        assertEquals(0, next.percent)
        assertTrue(next.active)
    }

    @Test
    fun workerAddedMidBatchExpandsDenominator() {
        val tracker = WorkerTaskProgressTracker()
        val two = tracker.update(setOf("node:a", "node:b"), setOf("node:a", "node:b"))
        assertEquals(2, two.total)

        val three = tracker.update(
            activeKeys = setOf("node:a", "node:b", "node:c"),
            visibleKeys = setOf("node:a", "node:b", "node:c"),
        )
        assertEquals(TaskProgressState.DETERMINATE, three.state)
        assertEquals(0, three.completed)
        assertEquals(3, three.total)
        assertEquals(0, three.percent)

        val thirdDone = tracker.update(
            activeKeys = setOf("node:a", "node:c"),
            visibleKeys = setOf("node:a", "node:b", "node:c"),
        )
        assertEquals(1, thirdDone.completed)
        assertEquals(3, thirdDone.total)
        assertEquals(33, thirdDone.percent)
        assertTrue(thirdDone.active)
    }

    @Test
    fun sameWorkerIdOnDifferentNodesCountsSeparately() {
        val tracker = WorkerTaskProgressTracker()
        val both = tracker.update(
            activeKeys = setOf("node-a:shared", "node-b:shared"),
            visibleKeys = setOf("node-a:shared", "node-b:shared"),
        )
        assertEquals(0, both.completed)
        assertEquals(2, both.total)

        val oneDone = tracker.update(
            activeKeys = setOf("node-b:shared"),
            visibleKeys = setOf("node-a:shared", "node-b:shared"),
        )
        assertEquals(1, oneDone.completed)
        assertEquals(2, oneDone.total)
        assertEquals(50, oneDone.percent)
    }

    @Test
    fun invisibleWorkersLeaveTheBatchDenominator() {
        val tracker = WorkerTaskProgressTracker()
        tracker.update(setOf("node:a", "node:b"), setOf("node:a", "node:b"))
        val afterRemoval = tracker.update(
            activeKeys = setOf("node:b"),
            visibleKeys = setOf("node:b"),
        )
        assertEquals(TaskProgressState.DETERMINATE, afterRemoval.state)
        assertEquals(0, afterRemoval.completed)
        assertEquals(1, afterRemoval.total)
        assertEquals(0, afterRemoval.percent)
    }
}
