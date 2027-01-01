package app.collab.ui

import androidx.compose.foundation.clickable
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import app.collab.R
import app.collab.data.ScheduleStore
import app.collab.schedule.ScheduleEntry
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter

@Composable
internal fun SchedulesSection(
    schedules: List<ScheduleEntry>,
) {
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .testTag("schedules_section"),
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 4.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Text(
                text = stringResource(R.string.schedule_section_title),
                style = MaterialTheme.typography.titleSmall,
                fontSize = 12.5.sp,
                fontWeight = FontWeight.SemiBold,
                color = MaterialTheme.colorScheme.primary,
                modifier = Modifier.weight(1f),
            )
            Text(
                text = schedules.size.toString(),
                style = MaterialTheme.typography.labelSmall,
                fontSize = 11.5.sp,
                fontWeight = FontWeight.SemiBold,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        if (schedules.isEmpty()) {
            Text(
                text = stringResource(R.string.schedules_empty_hint),
                style = MaterialTheme.typography.bodySmall,
                fontSize = 12.5.sp,
                lineHeight = 19.sp,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 4.dp, vertical = 12.dp)
                    .testTag("schedules_empty"),
            )
        } else {
            for (schedule in schedules) {
                ScheduleCard(schedule)
            }
        }
    }
}

@Composable
private fun ScheduleCard(schedule: ScheduleEntry) {
    val displayName = scheduleDisplayName(schedule)
    val cardAlpha = if (schedule.enabled) 1f else 0.5f
    var promptExpanded by rememberSaveable(schedule.id) { mutableStateOf(false) }
    var reportExpanded by rememberSaveable(schedule.id) { mutableStateOf(false) }
    GlassCard(
        hazeState = null,
        spec = GlassSpec.card(isSystemInDarkTheme()),
        shape = RoundedCornerShape(18.dp),
        modifier = Modifier
            .fillMaxWidth()
            .alpha(cardAlpha)
            .testTag("schedule_row_${schedule.id}"),
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(14.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                Text(
                    text = displayName,
                    style = MaterialTheme.typography.titleSmall,
                    fontSize = 14.sp,
                    fontWeight = FontWeight.SemiBold,
                    color = MaterialTheme.colorScheme.onSurface,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f),
                )
                if (schedule.builtin) {
                    Surface(
                        shape = RoundedCornerShape(8.dp),
                        color = MaterialTheme.colorScheme.secondaryContainer,
                        modifier = Modifier.testTag("schedule_builtin_badge_${schedule.id}"),
                    ) {
                        Text(
                            text = stringResource(R.string.schedule_builtin_badge),
                            style = MaterialTheme.typography.labelSmall,
                            fontSize = 10.sp,
                            fontWeight = FontWeight.SemiBold,
                            color = MaterialTheme.colorScheme.onSecondaryContainer,
                            modifier = Modifier.padding(horizontal = 6.dp, vertical = 2.dp),
                        )
                    }
                }
            }
            if (schedule.prompt.isNotBlank()) {
                Text(
                    text = schedule.prompt,
                    style = MaterialTheme.typography.bodySmall,
                    fontSize = 12.sp,
                    lineHeight = 18.sp,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = if (promptExpanded) Int.MAX_VALUE else 3,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier
                        .fillMaxWidth()
                        .clickable(role = Role.Button) { promptExpanded = !promptExpanded }
                        .testTag("schedule_prompt_${schedule.id}"),
                )
                Text(
                    text = stringResource(
                        if (promptExpanded) {
                            R.string.schedule_prompt_collapse
                        } else {
                            R.string.schedule_prompt_expand
                        },
                    ),
                    style = MaterialTheme.typography.labelSmall,
                    fontSize = 11.sp,
                    fontWeight = FontWeight.SemiBold,
                    color = MaterialTheme.colorScheme.primary,
                    modifier = Modifier
                        .clickable(role = Role.Button) { promptExpanded = !promptExpanded }
                        .padding(vertical = 2.dp)
                        .testTag("schedule_prompt_toggle_${schedule.id}"),
                )
            }
            Text(
                text = cadenceLabel(schedule),
                style = MaterialTheme.typography.labelMedium,
                fontSize = 12.sp,
                fontWeight = FontWeight.SemiBold,
                color = MaterialTheme.colorScheme.primary,
            )
            if (schedule.enabled) {
                Text(
                    text = nextRunLabel(schedule),
                    style = MaterialTheme.typography.bodySmall,
                    fontSize = 11.5.sp,
                    lineHeight = 16.sp,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            } else {
                Text(
                    text = stringResource(R.string.schedule_paused),
                    style = MaterialTheme.typography.bodySmall,
                    fontSize = 11.5.sp,
                    lineHeight = 16.sp,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            val lastStatus = schedule.lastStatus
            val lastRunAt = schedule.lastRunAt
            val lastReport = schedule.lastReport?.trim().orEmpty()
            if (lastStatus != null || lastRunAt != null || lastReport.isNotEmpty()) {
                Hairline(modifier = Modifier.padding(vertical = 2.dp))
                Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        Text(
                            text = stringResource(R.string.schedule_last_run_title),
                            style = MaterialTheme.typography.labelSmall,
                            fontSize = 11.sp,
                            fontWeight = FontWeight.SemiBold,
                            color = MaterialTheme.colorScheme.onSurface,
                        )
                        if (lastStatus != null) {
                            ScheduleStatusChip(
                                status = lastStatus,
                                modifier = Modifier.testTag("schedule_last_status_${schedule.id}"),
                            )
                        }
                        if (lastRunAt != null) {
                            Text(
                                text = rememberFormattedTime(lastRunAt),
                                style = MaterialTheme.typography.labelSmall,
                                fontSize = 10.5.sp,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                    }
                    if (lastReport.isNotEmpty()) {
                        Text(
                            text = lastReport,
                            style = MaterialTheme.typography.bodySmall,
                            fontSize = 11.5.sp,
                            lineHeight = 16.sp,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            maxLines = if (reportExpanded) Int.MAX_VALUE else 4,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier
                                .fillMaxWidth()
                                .clickable(role = Role.Button) { reportExpanded = !reportExpanded }
                                .testTag("schedule_last_report_${schedule.id}"),
                        )
                        Text(
                            text = stringResource(
                                if (reportExpanded) {
                                    R.string.schedule_prompt_collapse
                                } else {
                                    R.string.schedule_prompt_expand
                                },
                            ),
                            style = MaterialTheme.typography.labelSmall,
                            fontSize = 11.sp,
                            fontWeight = FontWeight.SemiBold,
                            color = MaterialTheme.colorScheme.primary,
                            modifier = Modifier
                                .clickable(role = Role.Button) { reportExpanded = !reportExpanded }
                                .padding(vertical = 2.dp)
                                .testTag("schedule_last_report_toggle_${schedule.id}"),
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun ScheduleStatusChip(status: String, modifier: Modifier = Modifier) {
    val container = when (status) {
        ScheduleEntry.STATUS_ERROR -> MaterialTheme.colorScheme.errorContainer
        ScheduleEntry.STATUS_SUCCESS -> MaterialTheme.colorScheme.primary.copy(alpha = 0.12f)
        ScheduleEntry.STATUS_RUNNING -> MaterialTheme.colorScheme.secondaryContainer
        else -> MaterialTheme.colorScheme.surfaceVariant
    }
    val content = when (status) {
        ScheduleEntry.STATUS_ERROR -> MaterialTheme.colorScheme.onErrorContainer
        ScheduleEntry.STATUS_SUCCESS -> MaterialTheme.colorScheme.primary
        ScheduleEntry.STATUS_RUNNING -> MaterialTheme.colorScheme.onSecondaryContainer
        else -> MaterialTheme.colorScheme.onSurfaceVariant
    }
    Surface(
        shape = RoundedCornerShape(8.dp),
        color = container,
    ) {
        Text(
            text = statusLabel(status),
            style = MaterialTheme.typography.labelSmall,
            fontSize = 10.sp,
            fontWeight = FontWeight.SemiBold,
            color = content,
            modifier = modifier.padding(horizontal = 6.dp, vertical = 2.dp),
        )
    }
}

@Composable
private fun scheduleDisplayName(schedule: ScheduleEntry): String =
    if (schedule.builtin && schedule.id == ScheduleStore.BUILTIN_CONSOLIDATE_ID) {
        stringResource(R.string.schedule_builtin_consolidate_name)
    } else {
        schedule.name
    }

@Composable
internal fun cadenceLabel(schedule: ScheduleEntry): String = when (schedule.kind) {
    ScheduleEntry.KIND_DAILY -> stringResource(
        R.string.schedule_kind_daily,
        schedule.localTime.orEmpty(),
    )
    else -> stringResource(R.string.schedule_kind_interval, schedule.everyMinutes ?: 0)
}

@Composable
private fun nextRunLabel(schedule: ScheduleEntry): String {
    val next = schedule.nextRunAt
    if (next == null) return stringResource(R.string.schedule_not_scheduled)
    val formatted = rememberFormattedTime(next)
    return stringResource(R.string.schedule_next_run, formatted)
}

@Composable
private fun rememberFormattedTime(epochMillis: Long): String {
    return remember(epochMillis) {
        DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm")
            .format(Instant.ofEpochMilli(epochMillis).atZone(ZoneId.systemDefault()))
    }
}

@Composable
private fun statusLabel(status: String): String = stringResource(
    when (status) {
        ScheduleEntry.STATUS_RUNNING -> R.string.schedule_status_running
        ScheduleEntry.STATUS_SUCCESS -> R.string.schedule_status_success
        ScheduleEntry.STATUS_ERROR -> R.string.schedule_status_error
        ScheduleEntry.STATUS_STOPPED -> R.string.schedule_status_stopped
        else -> R.string.schedule_status_running
    },
)
