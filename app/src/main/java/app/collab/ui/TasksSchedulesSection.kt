package app.collab.ui

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import app.collab.R
import app.collab.data.ScheduleStore
import app.collab.schedule.ScheduleEntry
import app.collab.schedule.ScheduleEvaluator
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter

@Composable
internal fun SchedulesSection(
    schedules: List<ScheduleEntry>,
    onToggle: (String, Boolean) -> Unit,
    onDelete: (String) -> Unit,
    onUpdateTime: (String, String) -> Unit,
) {
    if (schedules.isEmpty()) return
    var editing by remember { mutableStateOf<ScheduleEntry?>(null) }
    editing?.let { schedule ->
        ScheduleTimeDialog(
            schedule = schedule,
            onDismiss = { editing = null },
            onSave = { time ->
                onUpdateTime(schedule.id, time)
                editing = null
            },
        )
    }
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
        for (schedule in schedules) {
            ScheduleCard(
                schedule = schedule,
                onToggle = { enabled -> onToggle(schedule.id, enabled) },
                onDelete = { onDelete(schedule.id) },
                onEditTime = { editing = schedule },
            )
        }
    }
}

@Composable
private fun ScheduleCard(
    schedule: ScheduleEntry,
    onToggle: (Boolean) -> Unit,
    onDelete: () -> Unit,
    onEditTime: () -> Unit,
) {
    val displayName = scheduleDisplayName(schedule)
    val enabledDescription = stringResource(R.string.schedule_enabled_description, displayName)
    val deleteDescription = stringResource(R.string.schedule_delete_description, displayName)
    Surface(
        modifier = Modifier
            .fillMaxWidth()
            .testTag("schedule_row_${schedule.id}"),
        shape = RoundedCornerShape(18.dp),
        color = MaterialTheme.colorScheme.surface,
        border = BorderStroke(1.dp, LocalCollabColors.current.cardBorder),
        tonalElevation = 0.dp,
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(start = 14.dp, end = 4.dp, top = 10.dp, bottom = 10.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Column(
                modifier = Modifier.weight(1f),
                verticalArrangement = Arrangement.spacedBy(3.dp),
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
                Text(
                    text = cadenceLabel(schedule),
                    style = MaterialTheme.typography.bodySmall,
                    fontSize = 12.sp,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                Text(
                    text = nextRunLabel(schedule),
                    style = MaterialTheme.typography.bodySmall,
                    fontSize = 12.sp,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                schedule.lastStatus?.let { status ->
                    Text(
                        text = stringResource(R.string.schedule_last_status, statusLabel(status)),
                        style = MaterialTheme.typography.labelSmall,
                        fontSize = 11.sp,
                        color = if (status == ScheduleEntry.STATUS_ERROR) {
                            MaterialTheme.colorScheme.error
                        } else {
                            MaterialTheme.colorScheme.onSurfaceVariant
                        },
                    )
                }
            }
            Switch(
                checked = schedule.enabled,
                onCheckedChange = onToggle,
                modifier = Modifier
                    .testTag("schedule_switch_${schedule.id}")
                    .semantics { contentDescription = enabledDescription },
            )
            if (schedule.kind == ScheduleEntry.KIND_DAILY) {
                TextButton(
                    onClick = onEditTime,
                    modifier = Modifier.testTag("schedule_time_edit_${schedule.id}"),
                ) {
                    Text(
                        text = stringResource(R.string.schedule_edit_time),
                        style = MaterialTheme.typography.labelMedium,
                        fontSize = 12.sp,
                    )
                }
            }
            if (!schedule.builtin) {
                IconButton(
                    onClick = onDelete,
                    modifier = Modifier
                        .size(44.dp)
                        .testTag("schedule_delete_${schedule.id}"),
                ) {
                    Icon(
                        imageVector = Icons.Default.Delete,
                        contentDescription = deleteDescription,
                        tint = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.size(20.dp),
                    )
                }
            }
        }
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
private fun ScheduleTimeDialog(
    schedule: ScheduleEntry,
    onDismiss: () -> Unit,
    onSave: (String) -> Unit,
) {
    var time by remember(schedule.id, schedule.localTime) {
        mutableStateOf(schedule.localTime.orEmpty())
    }
    val valid = ScheduleEvaluator.parseLocalTime(time) != null
    AlertDialog(
        onDismissRequest = onDismiss,
        modifier = Modifier.testTag("schedule_time_dialog"),
        title = { Text(stringResource(R.string.schedule_time_dialog_title)) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(
                    text = scheduleDisplayName(schedule),
                    style = MaterialTheme.typography.titleSmall,
                    fontWeight = FontWeight.SemiBold,
                    color = MaterialTheme.colorScheme.onSurface,
                )
                OutlinedTextField(
                    value = time,
                    onValueChange = { time = it },
                    label = { Text(stringResource(R.string.schedule_time_input_label)) },
                    singleLine = true,
                    isError = time.isNotBlank() && !valid,
                    modifier = Modifier
                        .fillMaxWidth()
                        .testTag("schedule_time_input"),
                )
                if (time.isNotBlank() && !valid) {
                    Text(
                        text = stringResource(R.string.schedule_time_invalid),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.error,
                    )
                }
            }
        },
        confirmButton = {
            TextButton(
                onClick = { onSave(time.trim()) },
                enabled = valid,
                modifier = Modifier.testTag("schedule_time_save"),
            ) {
                Text(stringResource(R.string.action_save))
            }
        },
        dismissButton = {
            TextButton(
                onClick = onDismiss,
                modifier = Modifier.testTag("schedule_time_cancel"),
            ) {
                Text(stringResource(R.string.action_cancel))
            }
        },
    )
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
