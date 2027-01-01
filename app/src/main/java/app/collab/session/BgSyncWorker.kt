package app.collab.session

import android.content.Context
import androidx.work.CoroutineWorker
import androidx.work.WorkerParameters
import app.collab.CollabApplication
import kotlinx.coroutines.withTimeoutOrNull

/**
 * WorkManager periodic job: one bounded summary poll per paired node while tracked active workers
 * exist, then due scheduled tasks run serially to completion through the standalone agent within a
 * bounded window so the worker finishes well inside WorkManager's 10-minute limit.
 */
class BgSyncWorker(
    appContext: Context,
    params: WorkerParameters,
) : CoroutineWorker(appContext, params) {
    override suspend fun doWork(): Result {
        val application = applicationContext as? CollabApplication ?: return Result.success()
        val container = application.container
        if (!container.open()) return Result.success()
        val stores = container.stores ?: return Result.success()
        val runner = BackgroundWorkRunner(
            hasTrackedActiveWorkers = {
                stores.cache.listTrackedActiveWorkers().any { it.workerIds.isNotEmpty() }
            },
            pairedNodeIds = { stores.cache.listPaired().map { it.nodeId } },
            pollNode = { nodeId ->
                withTimeoutOrNull(POLL_TIMEOUT_MS) { container.sync?.refreshNow(nodeId) }
            },
            runDueSchedules = { now -> container.scheduledTaskRunner?.runDueSchedules(now) ?: 0 },
            now = { System.currentTimeMillis() },
        )
        withTimeoutOrNull(BACKGROUND_RUN_TIMEOUT_MS) { runner.run() }
        return Result.success()
    }

    companion object {
        const val POLL_TIMEOUT_MS = 10_000L
        const val BACKGROUND_RUN_TIMEOUT_MS = 8 * 60_000L
    }
}
