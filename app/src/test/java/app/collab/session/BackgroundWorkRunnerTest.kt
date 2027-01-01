package app.collab.session

import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class BackgroundWorkRunnerTest {
    @Test
    fun pollsEachPairedNodeOnlyWhileTrackedActiveWorkersExist() = runTest {
        val polled = mutableListOf<String>()
        var tracked = false
        val runner = BackgroundWorkRunner(
            hasTrackedActiveWorkers = { tracked },
            pairedNodeIds = { listOf("node-1", "node-2") },
            pollNode = { nodeId -> polled += nodeId },
            isDirectorBusy = { false },
            runDueSchedules = { 0 },
            now = { 100L },
        )
        runner.run()
        assertTrue(polled.isEmpty())

        tracked = true
        val outcome = runner.run()
        assertEquals(listOf("node-1", "node-2"), polled)
        assertEquals(2, outcome.polledNodes)
    }

    @Test
    fun schedulesAreSkippedWhileDirectorIsBusy() = runTest {
        var busy = true
        val evaluatedAt = mutableListOf<Long>()
        val runner = BackgroundWorkRunner(
            hasTrackedActiveWorkers = { false },
            pairedNodeIds = { emptyList() },
            pollNode = { },
            isDirectorBusy = { busy },
            runDueSchedules = { now ->
                evaluatedAt += now
                1
            },
            now = { 42L },
        )
        val busyOutcome = runner.run()
        assertTrue(busyOutcome.schedulesSkippedBusy)
        assertEquals(0, busyOutcome.schedulesStarted)
        assertTrue(evaluatedAt.isEmpty())

        busy = false
        val idleOutcome = runner.run()
        assertFalse(idleOutcome.schedulesSkippedBusy)
        assertEquals(1, idleOutcome.schedulesStarted)
        assertEquals(listOf(42L), evaluatedAt)
    }

}
