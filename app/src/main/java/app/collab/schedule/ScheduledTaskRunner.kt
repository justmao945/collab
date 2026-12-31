package app.collab.schedule

/**
 * Background entry point for scheduled tasks. The periodic WorkManager job calls this only while
 * the local Director is idle; an implementation must start due tasks (once each) and return how
 * many it started, or return 0 without side effects when its own idle check fails so the next
 * cycle retries.
 */
interface ScheduledTaskRunner {
    suspend fun runDueSchedules(now: Long): Int
}
