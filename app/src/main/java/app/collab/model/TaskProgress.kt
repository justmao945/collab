package app.collab.model

import app.collab.db.TodoEntity
import kotlin.math.roundToInt

/** Appearance/accessibility state for the Apps button task-progress ring. */
enum class TaskProgressState { INACTIVE, INDETERMINATE, DETERMINATE, COMPLETE }

data class TaskProgress(
    val state: TaskProgressState = TaskProgressState.INACTIVE,
    val completed: Int = 0,
    val total: Int = 0,
    val percent: Int? = null,
    val active: Boolean = false,
) {
    val showRing: Boolean get() = state != TaskProgressState.INACTIVE
}

/**
 * Real task progress from the Director plan and active work. A plan supplies an exact completed
 * fraction; without a plan only an honest indeterminate state may be shown. Context usage is
 * deliberately not an input.
 */
object TaskProgressLogic {
    fun hasActiveWork(workers: List<WorkerSummary>, directorActive: Boolean): Boolean =
        directorActive || workers.any { it.status in ACTIVE_WORKER_STATUSES }

    fun from(todos: List<TodoEntity>, directorActive: Boolean, workers: List<WorkerSummary>): TaskProgress =
        from(todos, hasActiveWork(workers, directorActive))

    fun from(todos: List<TodoEntity>, activeWork: Boolean): TaskProgress {
        val total = todos.size
        if (total == 0) {
            return if (activeWork) {
                TaskProgress(state = TaskProgressState.INDETERMINATE, active = true)
            } else {
                TaskProgress()
            }
        }
        val completed = todos.count { it.done }.coerceIn(0, total)
        val percent = ((completed * 100.0) / total).roundToInt().coerceIn(0, 100)
        if (completed == total) {
            return TaskProgress(
                state = TaskProgressState.COMPLETE,
                completed = completed,
                total = total,
                percent = 100,
                active = activeWork,
            )
        }
        return TaskProgress(
            state = TaskProgressState.DETERMINATE,
            completed = completed,
            total = total,
            percent = percent,
            active = activeWork,
        )
    }
}
