package app.collab.schedule

import java.time.ZoneId
import java.time.ZonedDateTime
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ScheduleFormattingTest {
    private val zone = ZoneId.of("Asia/Shanghai")

    private fun at(year: Int, month: Int, day: Int, hour: Int, minute: Int): Long =
        ZonedDateTime.of(year, month, day, hour, minute, 0, 0, zone).toInstant().toEpochMilli()

    private fun interval(minutes: Int, builtin: Boolean = false): ScheduleEntry = ScheduleEntry(
        id = "s",
        name = "s",
        prompt = "p",
        kind = ScheduleEntry.KIND_INTERVAL,
        everyMinutes = minutes,
        builtin = builtin,
    )

    @Test
    fun friendlyTimeNamesTodayAndTomorrowAcrossMidnight() {
        val now = at(2027, 1, 1, 23, 30)
        assertEquals("今天 23:55", formatScheduleTime(at(2027, 1, 1, 23, 55), now, zone, true))
        assertEquals("Today 23:55", formatScheduleTime(at(2027, 1, 1, 23, 55), now, zone, false))
        assertEquals("明天 00:15", formatScheduleTime(at(2027, 1, 2, 0, 15), now, zone, true))
        assertEquals("Tomorrow 00:15", formatScheduleTime(at(2027, 1, 2, 0, 15), now, zone, false))
        // Crossing the year boundary is still "tomorrow", not a full date.
        val newYearEve = at(2027, 12, 31, 23, 50)
        assertEquals("明天 00:10", formatScheduleTime(at(2028, 1, 1, 0, 10), newYearEve, zone, true))
        assertEquals("Tomorrow 00:10", formatScheduleTime(at(2028, 1, 1, 0, 10), newYearEve, zone, false))
    }

    @Test
    fun friendlyTimeFormatsOtherDaysByYear() {
        val now = at(2027, 1, 1, 10, 0)
        val sameYear = at(2027, 3, 5, 9, 7)
        assertEquals("3月5日 09:07", formatScheduleTime(sameYear, now, zone, true))
        assertEquals("Mar 5 09:07", formatScheduleTime(sameYear, now, zone, false))
        val otherYear = at(2028, 12, 31, 18, 45)
        assertEquals("2028年12月31日 18:45", formatScheduleTime(otherYear, now, zone, true))
        assertEquals("Dec 31, 2028 18:45", formatScheduleTime(otherYear, now, zone, false))
        val past = at(2026, 11, 20, 8, 5)
        assertEquals("2026年11月20日 08:05", formatScheduleTime(past, now, zone, true))
        assertEquals("Nov 20, 2026 08:05", formatScheduleTime(past, now, zone, false))
    }

    @Test
    fun cadenceCollapsesMinutesIntoHoursDaysAndDaily() {
        val daily = ScheduleEntry(id = "d", kind = ScheduleEntry.KIND_DAILY, localTime = "03:30")
        assertEquals("每天", cadenceShortLabel(daily, true))
        assertEquals("Daily", cadenceShortLabel(daily, false))
        assertEquals("每小时", cadenceShortLabel(interval(60), true))
        assertEquals("Hourly", cadenceShortLabel(interval(60), false))
        assertEquals("每 2 小时", cadenceShortLabel(interval(120), true))
        assertEquals("Every 2 hours", cadenceShortLabel(interval(120), false))
        assertEquals("每天", cadenceShortLabel(interval(1440), true))
        assertEquals("Daily", cadenceShortLabel(interval(1440), false))
        assertEquals("每 2 天", cadenceShortLabel(interval(2880), true))
        assertEquals("Every 2 days", cadenceShortLabel(interval(2880), false))
        assertEquals("每 90 分钟", cadenceShortLabel(interval(90), true))
        assertEquals("Every 90 min", cadenceShortLabel(interval(90), false))
    }

    @Test
    fun builtinSchedulesPrefixTheirCadence() {
        val dailyBuiltin = ScheduleEntry(
            id = "b",
            kind = ScheduleEntry.KIND_DAILY,
            localTime = "03:30",
            builtin = true,
        )
        assertEquals("内置 · 每天", cadenceShortLabel(dailyBuiltin, true))
        assertEquals("Built-in · Daily", cadenceShortLabel(dailyBuiltin, false))
        assertEquals("内置 · 每小时", cadenceShortLabel(interval(60, builtin = true), true))
        assertEquals("Built-in · Hourly", cadenceShortLabel(interval(60, builtin = true), false))
    }

    @Test
    fun statusMapsErrorFirstThenPausedThenScheduled() {
        val base = ScheduleEntry(id = "s", kind = ScheduleEntry.KIND_DAILY, enabled = true)
        assertEquals(ScheduleStatusKind.SCHEDULED, scheduleStatusKind(base))
        assertEquals(ScheduleStatusKind.PAUSED, scheduleStatusKind(base.copy(enabled = false)))
        val error = base.copy(lastStatus = ScheduleEntry.STATUS_ERROR)
        assertEquals(ScheduleStatusKind.ATTENTION, scheduleStatusKind(error))
        assertEquals(ScheduleStatusKind.ATTENTION, scheduleStatusKind(error.copy(enabled = false)))
        assertEquals(
            ScheduleStatusKind.SCHEDULED,
            scheduleStatusKind(base.copy(lastStatus = ScheduleEntry.STATUS_SUCCESS)),
        )
        assertEquals(
            ScheduleStatusKind.SCHEDULED,
            scheduleStatusKind(base.copy(lastStatus = ScheduleEntry.STATUS_RUNNING)),
        )
        assertEquals(
            ScheduleStatusKind.PAUSED,
            scheduleStatusKind(base.copy(enabled = false, lastStatus = ScheduleEntry.STATUS_SUCCESS)),
        )
        assertEquals("需要留意", scheduleStatusLabel(ScheduleStatusKind.ATTENTION, true))
        assertEquals("Needs attention", scheduleStatusLabel(ScheduleStatusKind.ATTENTION, false))
        assertEquals("已暂停", scheduleStatusLabel(ScheduleStatusKind.PAUSED, true))
        assertEquals("Paused", scheduleStatusLabel(ScheduleStatusKind.PAUSED, false))
        assertEquals("已排期", scheduleStatusLabel(ScheduleStatusKind.SCHEDULED, true))
        assertEquals("Scheduled", scheduleStatusLabel(ScheduleStatusKind.SCHEDULED, false))
    }

    @Test
    fun clampThresholdsMatchCraftBoundaries() {
        assertFalse(shouldClampBrief("a".repeat(80)))
        assertTrue(shouldClampBrief("a".repeat(81)))
        assertFalse(shouldClampReport("r".repeat(260)))
        assertTrue(shouldClampReport("r".repeat(261)))
    }

    @Test
    fun groupingSortsUpcomingByNextRunAndPausedByRecency() {
        val upcomingEarly = ScheduleEntry(id = "c", enabled = true, nextRunAt = 100, createdAt = 3)
        val upcomingLate = ScheduleEntry(id = "a", enabled = true, nextRunAt = 300, createdAt = 1)
        val upcomingUnscheduled = ScheduleEntry(id = "b", enabled = true, nextRunAt = null, createdAt = 2)
        val pausedCreated = ScheduleEntry(id = "d", enabled = false, lastRunAt = null, createdAt = 500)
        val pausedRan = ScheduleEntry(id = "e", enabled = false, lastRunAt = 400, createdAt = 1)
        val pausedLatest = ScheduleEntry(id = "f", enabled = false, lastRunAt = 600, createdAt = 2)
        val groups = groupSchedules(
            listOf(upcomingLate, pausedRan, upcomingUnscheduled, pausedCreated, upcomingEarly, pausedLatest),
        )
        assertEquals(listOf("c", "a", "b"), groups.upcoming.map { it.id })
        assertEquals(listOf("f", "d", "e"), groups.paused.map { it.id })
    }
}
