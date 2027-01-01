package app.collab.ui

import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.wrapContentHeight
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import app.collab.R
import app.collab.data.ScheduleStore
import app.collab.schedule.ScheduleEntry
import app.collab.schedule.ScheduleStatusKind
import app.collab.schedule.cadenceShortLabel
import app.collab.schedule.formatScheduleTime
import app.collab.schedule.scheduleStatusKind
import app.collab.schedule.scheduleStatusLabel
import app.collab.schedule.shouldClampBrief
import app.collab.schedule.shouldClampReport
import java.time.ZoneId

/** Craft schedules palette tokens, kept opaque per the app's NO-GLASS surfaces. */
internal data class SchedulePalette(
    val field: Color,
    val secondary: Color,
    val tertiary: Color,
    val accentStrong: Color,
    val accentSoft: Color,
    val danger: Color,
    val dangerSoft: Color,
    val dangerLine: Color,
    val timingPillSurface: Color,
)

private val LightSchedulePalette = SchedulePalette(
    field = Color(0xFFF0F1F6), secondary = Color(0xFF626373), tertiary = Color(0xFF8B8C9C),
    accentStrong = Color(0xFF5147C5), accentSoft = Color(0xFFECEAFD),
    danger = Color(0xFFB0303A), dangerSoft = Color(0xFFFBEAEC), dangerLine = Color(0x38B0303A),
    timingPillSurface = Color.White,
)

private val DarkSchedulePalette = SchedulePalette(
    field = Color(0xFF20202B), secondary = Color(0xFFA5A5B4), tertiary = Color(0xFF747483),
    accentStrong = Color(0xFFC7BDFF), accentSoft = Color(0xFF282142),
    danger = Color(0xFFFF9A9A), dangerSoft = Color(0xFF3A2024), dangerLine = Color(0x47FF9A9A),
    timingPillSurface = Color(0xFF191922),
)

@Composable
internal fun schedulePalette(dark: Boolean = isSystemInDarkTheme()): SchedulePalette =
    remember(dark) { if (dark) DarkSchedulePalette else LightSchedulePalette }

@Composable
internal fun scheduleDisplayName(schedule: ScheduleEntry): String =
    if (schedule.builtin && schedule.id == ScheduleStore.BUILTIN_CONSOLIDATE_ID) {
        stringResource(R.string.schedule_builtin_consolidate_name)
    } else schedule.name

@Composable
internal fun ScheduleTaskCard(
    schedule: ScheduleEntry,
    nowMillis: Long,
    isChinese: Boolean,
    modifier: Modifier = Modifier,
) {
    val dark = isSystemInDarkTheme()
    val palette = schedulePalette(dark)
    val narrow = LocalConfiguration.current.screenWidthDp < 360
    val shape = RoundedCornerShape(if (narrow) 20.dp else 22.dp)
    val isError = schedule.lastStatus == ScheduleEntry.STATUS_ERROR
    val spec = GlassSpec.card(dark).let { base ->
        if (isError) base.copy(borderColor = palette.dangerLine) else base
    }
    val onSurface = MaterialTheme.colorScheme.onSurface
    var promptExpanded by rememberSaveable(schedule.id) { mutableStateOf(false) }
    var reportExpanded by rememberSaveable(schedule.id) { mutableStateOf(false) }
    val prompt = if (schedule.builtin) stringResource(R.string.schedule_builtin_consolidate_desc) else schedule.prompt
    val reportText = schedule.lastReport?.trim().orEmpty()
    GlassCard(
        spec = spec,
        shape = shape,
        border = true,
        modifier = modifier.fillMaxWidth().testTag("schedule_row_${schedule.id}"),
    ) {
        Column(
            modifier = Modifier.fillMaxWidth().padding(
                start = if (narrow) 13.dp else 16.dp,
                top = if (narrow) 13.dp else 15.dp,
                end = if (narrow) 13.dp else 16.dp,
                bottom = if (narrow) 12.dp else 14.dp,
            ),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(11.dp),
            ) {
                ScheduleKindTile(builtin = schedule.builtin, palette = palette)
                Column(modifier = Modifier.weight(1f)) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.Top,
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        Text(
                            text = scheduleDisplayName(schedule),
                            fontSize = 16.5.sp,
                            lineHeight = 22.sp,
                            fontWeight = FontWeight.SemiBold,
                            letterSpacing = (-0.2).sp,
                            color = onSurface,
                            maxLines = 2,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.weight(1f).padding(top = 1.dp),
                        )
                        val statusKind = scheduleStatusKind(schedule)
                        ScheduleStatusPill(
                            kind = statusKind,
                            label = scheduleStatusLabel(statusKind, isChinese),
                            palette = palette,
                            modifier = Modifier.testTag("schedule_last_status_${schedule.id}"),
                        )
                    }
                    if (prompt.isNotBlank()) {
                        val longBrief = shouldClampBrief(prompt)
                        val clamped = longBrief && !promptExpanded
                        Text(
                            text = prompt,
                            fontSize = 13.5.sp,
                            lineHeight = 19.5.sp,
                            color = palette.secondary,
                            maxLines = if (clamped) 2 else Int.MAX_VALUE,
                            overflow = if (clamped) TextOverflow.Ellipsis else TextOverflow.Clip,
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(top = 4.dp)
                                .testTag("schedule_prompt_${schedule.id}"),
                        )
                        if (longBrief) {
                            Text(
                                text = stringResource(
                                    if (promptExpanded) R.string.schedule_prompt_collapse
                                    else R.string.schedule_prompt_expand,
                                ),
                                fontSize = 11.5.sp,
                                fontWeight = FontWeight.SemiBold,
                                color = palette.accentStrong,
                                modifier = Modifier
                                    .heightIn(min = 32.dp)
                                    .wrapContentHeight(Alignment.CenterVertically)
                                    .clickable(role = Role.Button) { promptExpanded = !promptExpanded }
                                    .testTag("schedule_prompt_toggle_${schedule.id}"),
                            )
                        }
                    }
                }
            }
            ScheduleTimingRow(schedule, nowMillis, isChinese, palette, onSurface)
            if (reportText.isNotEmpty()) {
                ScheduleResultBlock(
                    schedule = schedule,
                    reportText = reportText,
                    nowMillis = nowMillis,
                    isChinese = isChinese,
                    palette = palette,
                    onSurface = onSurface,
                    reportExpanded = reportExpanded,
                    onToggleReport = { reportExpanded = !reportExpanded },
                )
            } else {
                ScheduleIdleRow(schedule = schedule, palette = palette)
            }
        }
    }
}

@Composable
private fun ScheduleKindTile(builtin: Boolean, palette: SchedulePalette) {
    Box(
        modifier = Modifier.size(42.dp).clip(RoundedCornerShape(14.dp)).background(palette.accentSoft),
        contentAlignment = Alignment.Center,
    ) {
        Icon(
            imageVector = if (builtin) ScheduleSparklesIcon else ScheduleClockIcon,
            contentDescription = null,
            tint = palette.accentStrong,
            modifier = Modifier.size(19.dp),
        )
    }
}

@Composable
private fun ScheduleStatusPill(
    kind: ScheduleStatusKind,
    label: String,
    palette: SchedulePalette,
    modifier: Modifier = Modifier,
) {
    val container = when (kind) {
        ScheduleStatusKind.ATTENTION -> palette.dangerSoft
        ScheduleStatusKind.PAUSED -> palette.field
        ScheduleStatusKind.SCHEDULED -> palette.accentSoft
    }
    val content = when (kind) {
        ScheduleStatusKind.ATTENTION -> palette.danger
        ScheduleStatusKind.PAUSED -> palette.secondary
        ScheduleStatusKind.SCHEDULED -> palette.accentStrong
    }
    Row(
        modifier = modifier
            .height(22.dp)
            .clip(RoundedCornerShape(50))
            .background(container)
            .padding(horizontal = 8.dp)
            .semantics(mergeDescendants = true) {},
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Box(modifier = Modifier.size(6.dp).clip(CircleShape).background(content))
        Spacer(Modifier.width(4.dp))
        Text(
            text = label,
            fontSize = 10.5.sp,
            fontWeight = FontWeight.SemiBold,
            color = content,
            maxLines = 1,
            softWrap = false,
        )
    }
}

@Composable
private fun ScheduleTimingRow(
    schedule: ScheduleEntry, nowMillis: Long, isChinese: Boolean,
    palette: SchedulePalette, onSurface: Color,
) {
    val enabled = schedule.enabled
    val isError = schedule.lastStatus == ScheduleEntry.STATUS_ERROR
    val iconTint = if (!enabled) palette.secondary else if (isError) palette.danger else palette.accentStrong
    val zone = remember { ZoneId.systemDefault() }
    val value = if (enabled) {
        schedule.nextRunAt?.let { formatScheduleTime(it, nowMillis, zone, isChinese) } ?: "—"
    } else {
        schedule.lastRunAt?.let { formatScheduleTime(it, nowMillis, zone, isChinese) }
            ?: stringResource(R.string.schedule_card_never_run)
    }
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(top = 12.dp)
            .clip(RoundedCornerShape(14.dp))
            .background(palette.field)
            .heightIn(min = 47.dp)
            .padding(horizontal = 11.dp, vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(9.dp),
    ) {
        Icon(
            imageVector = if (enabled) ScheduleClockIcon else ScheduleCheckCircleIcon,
            contentDescription = null,
            tint = iconTint,
            modifier = Modifier.size(15.dp),
        )
        Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(1.dp)) {
            Text(
                text = stringResource(
                    if (enabled) R.string.schedule_card_next_run else R.string.schedule_card_last_run,
                ),
                fontSize = 10.sp,
                lineHeight = 12.sp,
                fontWeight = FontWeight.SemiBold,
                letterSpacing = 0.3.sp,
                color = palette.tertiary,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            Text(
                text = value,
                fontSize = 13.sp,
                lineHeight = 17.sp,
                fontWeight = FontWeight.SemiBold,
                color = onSurface,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                style = TextStyle(fontFeatureSettings = "tnum"),
            )
        }
        Box(
            modifier = Modifier
                .clip(RoundedCornerShape(50))
                .background(palette.timingPillSurface)
                .padding(horizontal = 8.dp, vertical = 3.dp),
        ) {
            Text(
                text = cadenceShortLabel(schedule, isChinese),
                fontSize = 10.5.sp,
                fontWeight = FontWeight.Medium,
                color = palette.accentStrong,
                maxLines = 1,
                softWrap = false,
                overflow = TextOverflow.Ellipsis,
                modifier = if (schedule.builtin) {
                    Modifier.testTag("schedule_builtin_badge_${schedule.id}")
                } else {
                    Modifier
                },
            )
        }
    }
}

@Composable
private fun ScheduleResultBlock(
    schedule: ScheduleEntry, reportText: String, nowMillis: Long, isChinese: Boolean,
    palette: SchedulePalette, onSurface: Color, reportExpanded: Boolean, onToggleReport: () -> Unit,
) {
    val isError = schedule.lastStatus == ScheduleEntry.STATUS_ERROR
    if (isError) {
        ScheduleResultContent(
            schedule, reportText, nowMillis, isChinese, palette, onSurface,
            reportExpanded, onToggleReport,
            modifier = Modifier
                .fillMaxWidth()
                .padding(top = 11.dp)
                .clip(RoundedCornerShape(13.dp))
                .background(palette.dangerSoft)
                .padding(horizontal = 11.dp, vertical = 9.dp),
        )
    } else {
        Column(modifier = Modifier.fillMaxWidth()) {
            ScheduleHairline(topPadding = 11.dp)
            ScheduleResultContent(
                schedule, reportText, nowMillis, isChinese, palette, onSurface,
                reportExpanded, onToggleReport,
                modifier = Modifier.padding(top = 10.dp),
            )
        }
    }
}

@Composable
private fun ScheduleResultContent(
    schedule: ScheduleEntry, reportText: String, nowMillis: Long, isChinese: Boolean,
    palette: SchedulePalette, onSurface: Color, reportExpanded: Boolean,
    onToggleReport: () -> Unit, modifier: Modifier = Modifier,
) {
    val isError = schedule.lastStatus == ScheduleEntry.STATUS_ERROR
    val longReport = shouldClampReport(reportText)
    val clamped = longReport && !reportExpanded
    val zone = remember { ZoneId.systemDefault() }
    Column(modifier = modifier.fillMaxWidth()) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween,
        ) {
            Text(
                text = stringResource(
                    if (isError) R.string.schedule_card_latest_error else R.string.schedule_card_latest_result,
                ),
                fontSize = 10.5.sp,
                lineHeight = 13.sp,
                fontWeight = FontWeight.SemiBold,
                letterSpacing = 0.2.sp,
                color = if (isError) palette.danger else palette.tertiary,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f),
            )
            val lastRunAt = schedule.lastRunAt
            if (lastRunAt != null) {
                Text(
                    text = formatScheduleTime(lastRunAt, nowMillis, zone, isChinese),
                    fontSize = 10.sp,
                    lineHeight = 13.sp,
                    fontWeight = FontWeight.Medium,
                    color = palette.tertiary,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    style = TextStyle(fontFeatureSettings = "tnum"),
                    modifier = Modifier.padding(start = 10.dp),
                )
            }
        }
        Text(
            text = reportText,
            fontSize = 13.5.sp,
            lineHeight = 20.sp,
            color = onSurface,
            maxLines = if (clamped) 5 else Int.MAX_VALUE,
            overflow = if (clamped) TextOverflow.Ellipsis else TextOverflow.Clip,
            modifier = Modifier
                .fillMaxWidth()
                .padding(top = 5.dp)
                .testTag("schedule_last_report_${schedule.id}"),
        )
        if (longReport) {
            val rotation by animateFloatAsState(
                targetValue = if (reportExpanded) 180f else 0f,
                label = "schedule_report_chevron",
            )
            Row(
                modifier = Modifier
                    .padding(top = 2.dp)
                    .heightIn(min = 32.dp)
                    .clickable(role = Role.Button, onClick = onToggleReport)
                    .testTag("schedule_last_report_toggle_${schedule.id}"),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    text = stringResource(
                        if (reportExpanded) R.string.schedule_prompt_collapse
                        else R.string.schedule_prompt_expand,
                    ),
                    fontSize = 12.sp,
                    fontWeight = FontWeight.SemiBold,
                    color = palette.accentStrong,
                )
                Spacer(Modifier.width(4.dp))
                Icon(
                    imageVector = ScheduleChevronDownIcon,
                    contentDescription = null,
                    tint = palette.accentStrong,
                    modifier = Modifier.size(14.dp).rotate(rotation),
                )
            }
        }
    }
}

@Composable
private fun ScheduleIdleRow(schedule: ScheduleEntry, palette: SchedulePalette) {
    Column(modifier = Modifier.fillMaxWidth()) {
        ScheduleHairline(topPadding = 10.dp)
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(top = 9.dp)
                .testTag("schedule_idle_${schedule.id}"),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Box(
                modifier = Modifier
                    .size(5.dp)
                    .clip(CircleShape)
                    .background(palette.tertiary.copy(alpha = 0.6f)),
            )
            Spacer(Modifier.width(6.dp))
            Text(
                text = stringResource(
                    if (schedule.enabled) R.string.schedule_card_waiting_first_run
                    else R.string.schedule_card_no_runs_yet,
                ),
                fontSize = 11.5.sp,
                lineHeight = 15.sp,
                color = palette.tertiary,
            )
        }
    }
}

@Composable
private fun ScheduleHairline(topPadding: Dp) {
    val hairline = LocalCollabColors.current.cardBorder.copy(alpha = 0.6f)
    Box(modifier = Modifier.fillMaxWidth().padding(top = topPadding).height(1.dp).background(hairline))
}
