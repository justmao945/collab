package app.collab.schedule

import java.time.Instant
import java.time.LocalDate
import java.time.LocalTime
import java.time.ZoneId
import kotlinx.serialization.Serializable

/** One persisted scheduled prompt. JSON lives only in settings-KV; Room schema is unchanged. */
@Serializable
data class ScheduleEntry(
    val id: String = "",
    val name: String = "",
    val prompt: String = "",
    val kind: String = KIND_INTERVAL,
    val everyMinutes: Int? = null,
    val localTime: String? = null,
    val projectId: String? = null,
    val tier: String = "good",
    val enabled: Boolean = true,
    val builtin: Boolean = false,
    val lastRunAt: Long? = null,
    val nextRunAt: Long? = null,
    val lastStatus: String? = null,
    /** Final assistant text or error message of the last run, capped at [MAX_REPORT_CHARS]. */
    val lastReport: String? = null,
    val createdAt: Long = 0,
) {
    companion object {
        const val KIND_INTERVAL = "interval"
        const val KIND_DAILY = "daily"
        const val STATUS_RUNNING = "running"
        const val STATUS_SUCCESS = "success"
        const val STATUS_ERROR = "error"
        const val STATUS_STOPPED = "stopped"
        const val MAX_REPORT_CHARS = 4000
    }
}

/** Pure local-time schedule evaluator; no provider or Node calls. */
object ScheduleEvaluator {
    const val MIN_INTERVAL_MINUTES = 15
    const val MAX_INTERVAL_MINUTES = 7 * 24 * 60
    private const val MINUTE_MS = 60_000L
    private val TIME_PATTERN = Regex("^([01]?\\d|2[0-3]):([0-5]\\d)$")

    fun parseLocalTime(raw: String?): LocalTime? {
        val match = TIME_PATTERN.matchEntire(raw?.trim().orEmpty()) ?: return null
        val hour = match.groupValues[1].toIntOrNull() ?: return null
        val minute = match.groupValues[2].toIntOrNull() ?: return null
        return LocalTime.of(hour, minute)
    }

    fun isDue(
        schedule: ScheduleEntry,
        now: Long,
        zone: ZoneId = ZoneId.systemDefault(),
    ): Boolean {
        if (!schedule.enabled) return false
        return when (schedule.kind) {
            ScheduleEntry.KIND_INTERVAL -> {
                val every = schedule.everyMinutes?.takeIf { it >= MIN_INTERVAL_MINUTES } ?: return false
                val baseline = schedule.lastRunAt ?: schedule.createdAt
                now >= baseline + every * MINUTE_MS
            }

            ScheduleEntry.KIND_DAILY -> {
                val time = parseLocalTime(schedule.localTime) ?: return false
                val latest = latestOccurrence(time, now, zone) ?: return false
                val last = schedule.lastRunAt
                if (last != null) last < latest else schedule.createdAt <= latest
            }

            else -> false
        }
    }

    fun due(
        schedules: List<ScheduleEntry>,
        now: Long,
        zone: ZoneId = ZoneId.systemDefault(),
    ): List<ScheduleEntry> = schedules.filter { isDue(it, now, zone) }

    /** Next scheduled epoch millis strictly after [now] (or null when disabled/invalid). */
    fun nextRun(
        schedule: ScheduleEntry,
        now: Long,
        zone: ZoneId = ZoneId.systemDefault(),
    ): Long? {
        if (!schedule.enabled) return null
        return when (schedule.kind) {
            ScheduleEntry.KIND_INTERVAL -> {
                val every = schedule.everyMinutes?.takeIf { it >= MIN_INTERVAL_MINUTES }
                    ?: return null
                val period = every * MINUTE_MS
                val baseline = schedule.lastRunAt ?: schedule.createdAt
                if (baseline + period > now) {
                    baseline + period
                } else {
                    val steps = ((now - baseline) / period) + 1
                    baseline + steps * period
                }
            }

            ScheduleEntry.KIND_DAILY -> {
                val time = parseLocalTime(schedule.localTime) ?: return null
                val last = schedule.lastRunAt
                var day: LocalDate = Instant.ofEpochMilli(now).atZone(zone).toLocalDate()
                var candidate = day.atTime(time).atZone(zone).toInstant().toEpochMilli()
                while (candidate <= now || (last != null && candidate <= last)) {
                    day = day.plusDays(1)
                    candidate = day.atTime(time).atZone(zone).toInstant().toEpochMilli()
                }
                candidate
            }

            else -> null
        }
    }

    private fun latestOccurrence(time: LocalTime, now: Long, zone: ZoneId): Long? {
        return runCatching {
            var day: LocalDate = Instant.ofEpochMilli(now).atZone(zone).toLocalDate()
            var candidate = day.atTime(time).atZone(zone).toInstant().toEpochMilli()
            if (candidate > now) {
                day = day.minusDays(1)
                candidate = day.atTime(time).atZone(zone).toInstant().toEpochMilli()
            }
            candidate
        }.getOrNull()
    }
}
