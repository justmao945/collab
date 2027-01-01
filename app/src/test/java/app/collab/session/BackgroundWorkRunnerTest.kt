package app.collab.session

import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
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
    fun schedulesRunOnEveryPassIndependentlyOfDirectorChat() = runTest {
        val evaluatedAt = mutableListOf<Long>()
        val runner = BackgroundWorkRunner(
            hasTrackedActiveWorkers = { false },
            pairedNodeIds = { emptyList() },
            pollNode = { },
            runDueSchedules = { now ->
                evaluatedAt += now
                2
            },
            now = { 42L },
        )
        val outcome = runner.run()
        assertEquals(0, outcome.polledNodes)
        assertEquals(2, outcome.schedulesStarted)
        assertEquals(listOf(42L), evaluatedAt)
    }

    @Test
    fun scheduleFailureDoesNotBreakTheBackgroundPass() = runTest {
        val runner = BackgroundWorkRunner(
            hasTrackedActiveWorkers = { false },
            pairedNodeIds = { emptyList() },
            pollNode = { },
            runDueSchedules = { error("schedule runner failed") },
            now = { 7L },
        )
        val outcome = runner.run()
        assertEquals(0, outcome.polledNodes)
        assertEquals(0, outcome.schedulesStarted)
    }
}
