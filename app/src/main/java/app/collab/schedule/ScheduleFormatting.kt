package app.collab.schedule

import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale

/** Prompt briefs longer than this are clamped to two lines, matching Craft's TaskCard. */
const val SCHEDULE_BRIEF_CLAMP_LENGTH = 80

/** Reports longer than this are clamped to five lines until the reader expands them. */
const val SCHEDULE_REPORT_CLAMP_LENGTH = 260

private const val MINUTES_PER_HOUR = 60
private const val MINUTES_PER_DAY = 24 * 60

private val CLOCK_FORMAT: DateTimeFormatter = DateTimeFormatter.ofPattern("HH:mm", Locale.ROOT)
private val EN_MONTH_DAY: DateTimeFormatter = DateTimeFormatter.ofPattern("MMM d", Locale.ENGLISH)
private val EN_MONTH_DAY_YEAR: DateTimeFormatter = DateTimeFormatter.ofPattern("MMM d, yyyy", Locale.ENGLISH)

/** Tasks-screen groups: enabled schedules upcoming by next run, paused by recency. */
data class ScheduleGroups(
    val upcoming: List<ScheduleEntry>,
    val paused: List<ScheduleEntry>,
)

fun groupSchedules(schedules: List<ScheduleEntry>): ScheduleGroups = ScheduleGroups(
    upcoming = schedules
        .filter { it.enabled }
        .sortedWith(compareBy<ScheduleEntry> { it.nextRunAt ?: Long.MAX_VALUE }.thenBy { it.id }),
    paused = schedules
        .filter { !it.enabled }
        .sortedByDescending { it.lastRunAt ?: it.createdAt },
)

enum class ScheduleStatusKind { ATTENTION, PAUSED, SCHEDULED }

fun scheduleStatusKind(entry: ScheduleEntry): ScheduleStatusKind = when {
    entry.lastStatus == ScheduleEntry.STATUS_ERROR -> ScheduleStatusKind.ATTENTION
    !entry.enabled -> ScheduleStatusKind.PAUSED
    else -> ScheduleStatusKind.SCHEDULED
}

fun scheduleStatusLabel(kind: ScheduleStatusKind, isChinese: Boolean): String = when (kind) {
    ScheduleStatusKind.ATTENTION -> if (isChinese) "需要留意" else "Needs attention"
    ScheduleStatusKind.PAUSED -> if (isChinese) "已暂停" else "Paused"
    ScheduleStatusKind.SCHEDULED -> if (isChinese) "已排期" else "Scheduled"
}

/** A moment in words: today/tomorrow by name, then month/day, adding the year when it differs. */
fun formatScheduleTime(
    epochMillis: Long,
    nowMillis: Long,
    zone: ZoneId = ZoneId.systemDefault(),
    isChinese: Boolean = true,
): String {
    val dateTime = Instant.ofEpochMilli(epochMillis).atZone(zone)
    val today = Instant.ofEpochMilli(nowMillis).atZone(zone).toLocalDate()
    val date = dateTime.toLocalDate()
    val clock = CLOCK_FORMAT.format(dateTime)
    return when {
        date == today -> if (isChinese) "今天 $clock" else "Today $clock"
        date == today.plusDays(1) -> if (isChinese) "明天 $clock" else "Tomorrow $clock"
        date.year == today.year -> {
            val day = if (isChinese) {
                "${date.monthValue}月${date.dayOfMonth}日"
            } else {
                EN_MONTH_DAY.format(dateTime)
            }
            "$day $clock"
        }
        else -> {
            val day = if (isChinese) {
                "${date.year}年${date.monthValue}月${date.dayOfMonth}日"
            } else {
                EN_MONTH_DAY_YEAR.format(dateTime)
            }
            "$day $clock"
        }
    }
}

/** Compact cadence label for the timing row's pill, including the built-in prefix. */
fun cadenceShortLabel(entry: ScheduleEntry, isChinese: Boolean): String {
    val prefix = if (entry.builtin) {
        if (isChinese) "内置 · " else "Built-in · "
    } else {
        ""
    }
    val body = if (entry.kind == ScheduleEntry.KIND_DAILY) {
        if (isChinese) "每天" else "Daily"
    } else {
        val minutes = entry.everyMinutes ?: 0
        when {
            minutes > 0 && minutes % MINUTES_PER_DAY == 0 -> {
                val days = minutes / MINUTES_PER_DAY
                when {
                    days == 1 -> if (isChinese) "每天" else "Daily"
                    isChinese -> "每 $days 天"
                    else -> "Every $days days"
                }
            }

            minutes > 0 && minutes % MINUTES_PER_HOUR == 0 -> {
                val hours = minutes / MINUTES_PER_HOUR
                when {
                    hours == 1 -> if (isChinese) "每小时" else "Hourly"
                    isChinese -> "每 $hours 小时"
                    else -> "Every $hours hours"
                }
            }

            else -> if (isChinese) "每 $minutes 分钟" else "Every $minutes min"
        }
    }
    return prefix + body
}

fun shouldClampBrief(prompt: String): Boolean = prompt.length > SCHEDULE_BRIEF_CLAMP_LENGTH

fun shouldClampReport(report: String): Boolean = report.length > SCHEDULE_REPORT_CLAMP_LENGTH
