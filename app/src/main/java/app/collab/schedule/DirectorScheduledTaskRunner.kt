package app.collab.schedule

import app.collab.data.ScheduleStore
import app.collab.director.DirectorEngine

/**
 * Periodic-worker implementation: evaluates [ScheduleStore.due] at [now] and starts each due
 * schedule once through [DirectorEngine.runScheduledPrompt]. Returns 0 without side effects when
 * the Director is busy so the next cycle retries.
 */
class DirectorScheduledTaskRunner(
    private val schedules: ScheduleStore,
    private val director: DirectorEngine,
) : ScheduledTaskRunner {
    override suspend fun runDueSchedules(now: Long): Int {
        if (director.state.value.active) return 0
        var started = 0
        for (entry in schedules.due(now)) {
            if (director.runScheduledPrompt(entry.id)) started++
        }
        return started
    }
}
