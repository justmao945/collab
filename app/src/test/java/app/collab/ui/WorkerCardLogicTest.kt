package app.collab.ui

import app.collab.model.ChildAgentTier
import app.collab.model.WorkerDisplay
import app.collab.model.WorkerSummary
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class WorkerCardLogicTest {
    @Test
    fun tierResolvesFromTierFieldThenProfileIdWithUnknownFallback() {
        assertEquals(
            ChildAgentTier.SLOW,
            WorkerCardLogic.tier(WorkerSummary(id = "w1", tier = "slow", profileId = "p-slow")),
        )
        assertEquals(
            ChildAgentTier.GOOD,
            WorkerCardLogic.tier(WorkerSummary(id = "w1", profileId = "omp-good")),
        )
        assertEquals(
            ChildAgentTier.SMALL,
            WorkerCardLogic.tier(WorkerSummary(id = "w1", profileId = "small")),
        )
        assertNull(WorkerCardLogic.tier(WorkerSummary(id = "w1", profileId = "p-custom")))
    }

    @Test
    fun phasePrefersExplicitValueAndFallsBackToStatusAndActivity() {
        assertEquals(
            WorkerPhase.THINKING,
            WorkerCardLogic.phase(WorkerSummary(id = "w", status = "running", phase = "thinking")),
        )
        assertEquals(
            WorkerPhase.WORKING,
            WorkerCardLogic.phase(WorkerSummary(id = "w", status = "queued", phase = "working")),
        )
        assertEquals(
            WorkerPhase.WAITING,
            WorkerCardLogic.phase(WorkerSummary(id = "w", status = "running", phase = "waiting")),
        )
        // Unknown phase values fall back to status/activity inference.
        assertEquals(
            WorkerPhase.WAITING,
            WorkerCardLogic.phase(WorkerSummary(id = "w", status = "queued", phase = "bogus")),
        )
        assertEquals(
            WorkerPhase.THINKING,
            WorkerCardLogic.phase(WorkerSummary(id = "w", status = "running", currentActivity = " ")),
        )
        assertEquals(
            WorkerPhase.WORKING,
            WorkerCardLogic.phase(
                WorkerSummary(id = "w", status = "running", currentActivity = "Editing files"),
            ),
        )
        assertEquals(
            WorkerPhase.COMPLETED,
            WorkerCardLogic.phase(WorkerSummary(id = "w", status = "idle")),
        )
        for (status in listOf("failed", "cancelled", "interrupted")) {
            assertEquals(
                WorkerPhase.FAILED,
                WorkerCardLogic.phase(WorkerSummary(id = "w", status = status)),
            )
        }
    }

    @Test
    fun displayTitlePrefersTitleAndFallsBackToProfileName() {
        val worker = WorkerSummary(
            id = "w1",
            name = "Small Worker",
            title = "Small Worker",
            profileName = "Small Worker",
            modelName = "DeepSeek V4.1 Flash",
        )
        assertEquals("Small Worker", WorkerDisplay.title(worker))
        assertEquals("Small Worker · DeepSeek V4.1 Flash", WorkerDisplay.cardMeta(worker))
        assertEquals("Fix login flow", WorkerDisplay.title(worker.copy(title = "Fix login flow")))
        assertEquals("Fix login flow", WorkerDisplay.title(worker.copy(title = "  Fix login flow  ")))
        assertEquals("Fix task", WorkerDisplay.title(worker.copy(title = "Fix task", name = "Small Worker")))
        assertEquals("w1", WorkerDisplay.title(worker.copy(title = "", name = "")))
        assertEquals("Small Worker", WorkerDisplay.cardMeta(worker.copy(modelName = "")))
    }

    @Test
    fun elapsedUsesWallClockWhileRunningAndStoredValueWhenTerminal() {
        val running = WorkerSummary(
            id = "w",
            status = "running",
            startedAt = 10_000L,
            elapsedMs = 3_000L,
        )
        assertEquals(15_000L, WorkerCardLogic.elapsedMs(running, nowMs = 25_000L))
        assertEquals("00:15", WorkerCardLogic.elapsedText(running, nowMs = 25_000L))
        assertEquals(5_000L, WorkerCardLogic.elapsedMs(running.copy(startedAt = 20_000L), nowMs = 25_000L))
        // Negative clock skew clamps at zero.
        assertEquals(0L, WorkerCardLogic.elapsedMs(running, nowMs = 1_000L))
        // Active workers without startedAt keep the stored elapsed value.
        assertEquals(3_000L, WorkerCardLogic.elapsedMs(running.copy(startedAt = 0L), nowMs = 90_000L))
        assertEquals("00:03", WorkerCardLogic.elapsedText(running.copy(startedAt = 0L), nowMs = 90_000L))
        assertEquals(3_000L, WorkerCardLogic.elapsedMs(running.copy(startedAt = -1L), nowMs = 90_000L))
        val done = WorkerSummary(id = "w", status = "idle", startedAt = 10_000L, elapsedMs = 65_000L)
        assertEquals(65_000L, WorkerCardLogic.elapsedMs(done, nowMs = 999_000L))
        assertEquals("01:05", WorkerCardLogic.elapsedText(done, nowMs = 999_000L))
        val queued = WorkerSummary(id = "w", status = "queued", startedAt = 10_000L, elapsedMs = 5_000L)
        assertEquals(0L, WorkerCardLogic.elapsedMs(queued, nowMs = 50_000L))
    }
}
