package app.collab.model

import app.collab.db.TodoEntity
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class TaskProgressLogicTest {
    private fun todo(id: String, done: Boolean) = TodoEntity(
        id = id,
        text = "Task $id",
        done = done,
        createdAt = 1L,
        updatedAt = 1L,
    )

    @Test
    fun emptyPlanWithoutActiveWorkIsInactive() {
        val progress = TaskProgressLogic.from(emptyList(), activeWork = false)
        assertEquals(TaskProgressState.INACTIVE, progress.state)
        assertFalse(progress.showRing)
        assertNull(progress.percent)
        assertFalse(progress.active)
    }

    @Test
    fun activeWorkWithoutPlanIsIndeterminate() {
        val progress = TaskProgressLogic.from(emptyList(), activeWork = true)
        assertEquals(TaskProgressState.INDETERMINATE, progress.state)
        assertTrue(progress.showRing)
        assertNull(progress.percent)
        assertTrue(progress.active)
    }

    @Test
    fun planFractionUsesCompletedTodoCountAndRounds() {
        val progress = TaskProgressLogic.from(
            listOf(todo("1", true), todo("2", false), todo("3", false)),
            activeWork = true,
        )
        assertEquals(TaskProgressState.DETERMINATE, progress.state)
        assertEquals(1, progress.completed)
        assertEquals(3, progress.total)
        assertEquals(33, progress.percent)
        assertTrue(progress.active)
    }

    @Test
    fun completePlanIsCompleteRegardlessOfActiveWork() {
        val todos = listOf(todo("1", true), todo("2", true))
        for (activeWork in listOf(false, true)) {
            val progress = TaskProgressLogic.from(todos, activeWork)
            assertEquals(TaskProgressState.COMPLETE, progress.state)
            assertEquals(2, progress.completed)
            assertEquals(2, progress.total)
            assertEquals(100, progress.percent)
            assertTrue(progress.showRing)
        }
    }

    @Test
    fun activeWorkIncludesDirectorAndOnlyQueuedOrRunningWorkers() {
        val idle = listOf(
            WorkerSummary(id = "idle", status = STATUS_IDLE),
            WorkerSummary(id = "failed", status = STATUS_FAILED),
            WorkerSummary(id = "cancelled", status = STATUS_CANCELLED),
        )
        assertFalse(TaskProgressLogic.hasActiveWork(idle, directorActive = false))
        assertTrue(TaskProgressLogic.hasActiveWork(idle, directorActive = true))
        assertTrue(
            TaskProgressLogic.hasActiveWork(
                idle + WorkerSummary(id = "running", status = STATUS_RUNNING),
                directorActive = false,
            ),
        )
        assertTrue(
            TaskProgressLogic.hasActiveWork(
                idle + WorkerSummary(id = "queued", status = STATUS_QUEUED),
                directorActive = false,
            ),
        )
        val progress = TaskProgressLogic.from(
            emptyList(),
            directorActive = false,
            workers = idle + WorkerSummary(id = "running", status = STATUS_RUNNING),
        )
        assertEquals(TaskProgressState.INDETERMINATE, progress.state)
    }
}
