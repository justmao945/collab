package app.collab.schedule

/**
 * Background entry point for scheduled tasks. The periodic WorkManager job calls this to run due
 * tasks to completion; an implementation returns how many schedules were actually executed.
 */
interface ScheduledTaskRunner {
    suspend fun runDueSchedules(now: Long): Int
}
