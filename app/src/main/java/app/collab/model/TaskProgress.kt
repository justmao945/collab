package app.collab.model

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
 * Tracks the current batch of subtask workers for the composer ring. A batch starts when active
 * workers appear, grows as more active workers join, and reports COMPLETE once every member of the
 * batch has finished. The next active workers start a fresh batch. Director activity alone never
 * opens a batch. Keys are caller-composed (e.g. nodeId + worker id) so equal ids on different
 * nodes stay distinct.
 */
class WorkerTaskProgressTracker {
    private val batchKeys = LinkedHashSet<String>()
    private var batchClosed = false

    fun update(activeKeys: Set<String>, visibleKeys: Set<String>): TaskProgress {
        batchKeys.retainAll(visibleKeys)
        if (batchClosed || batchKeys.isEmpty()) {
            if (activeKeys.isEmpty()) return TaskProgress()
            batchKeys.clear()
            batchClosed = false
        }
        batchKeys.addAll(activeKeys)
        val total = batchKeys.size
        if (activeKeys.isEmpty()) {
            batchClosed = true
            return TaskProgress(
                state = TaskProgressState.COMPLETE,
                completed = total,
                total = total,
                percent = 100,
                active = false,
            )
        }
        val done = batchKeys.count { it !in activeKeys }
        val percent = ((done * 100.0) / total).roundToInt().coerceIn(0, 100)
        return TaskProgress(
            state = TaskProgressState.DETERMINATE,
            completed = done,
            total = total,
            percent = percent,
            active = true,
        )
    }
}
