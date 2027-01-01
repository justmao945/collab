package app.collab.ui

import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import app.collab.CollabUiState
import app.collab.R
import app.collab.model.ACTIVE_WORKER_STATUSES
import app.collab.model.TaskProgress
import app.collab.model.TaskProgressState
import app.collab.model.WorkerTaskProgressTracker

/** Cached per worker-list change so streaming and unrelated recompositions stay cheap. */
@Composable
internal fun rememberTaskProgress(state: CollabUiState): TaskProgress {
    val tracker = remember { WorkerTaskProgressTracker() }
    return remember(state.workers, state.workerNodeIds) {
        val activeKeys = HashSet<String>()
        val visibleKeys = HashSet<String>()
        for (worker in state.workers) {
            val nodeId = state.workerNodeId(worker.id)
            val key = nodeId?.let { "$it:${worker.id}" } ?: worker.id
            visibleKeys += key
            if (worker.status in ACTIVE_WORKER_STATUSES) activeKeys += key
        }
        tracker.update(activeKeys, visibleKeys)
    }
}

@Composable
internal fun taskProgressDescription(progress: TaskProgress): String = when (progress.state) {
    TaskProgressState.INACTIVE -> stringResource(R.string.composer_task_progress_inactive)
    TaskProgressState.INDETERMINATE -> stringResource(R.string.composer_task_progress_active)
    TaskProgressState.DETERMINATE -> if (progress.active) {
        stringResource(
            R.string.composer_task_progress_active_count,
            progress.completed,
            progress.total,
        )
    } else {
        stringResource(R.string.composer_task_progress_count, progress.completed, progress.total)
    }
    TaskProgressState.COMPLETE ->
        stringResource(R.string.composer_task_progress_complete, progress.total)
}

@Composable
internal fun TaskProgressRing(progress: TaskProgress, modifier: Modifier = Modifier) {
    if (!progress.showRing) return
    val valueColor = if (progress.state == TaskProgressState.COMPLETE) {
        workerStatusColor("idle")
    } else {
        MaterialTheme.colorScheme.primary
    }
    ProgressRing(
        progress = progress.percent,
        indeterminate = progress.state == TaskProgressState.INDETERMINATE,
        active = progress.active && progress.state == TaskProgressState.DETERMINATE,
        modifier = modifier,
        strokeWidth = 2.dp,
        valueColor = valueColor,
    )
}
