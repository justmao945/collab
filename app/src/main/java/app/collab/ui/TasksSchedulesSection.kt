package app.collab.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.graphics.vector.path
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import app.collab.R
import app.collab.schedule.ScheduleEntry
import app.collab.schedule.groupSchedules

@Composable
internal fun SchedulesSection(schedules: List<ScheduleEntry>) {
    val groups = remember(schedules) { groupSchedules(schedules) }
    val nowMillis = remember { System.currentTimeMillis() }
    val isChinese = rememberIsChineseLocale()
    Column(
        modifier = Modifier.fillMaxWidth().testTag("schedules_section"),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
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
            Column(
                modifier = Modifier.fillMaxWidth(),
                verticalArrangement = Arrangement.spacedBy(20.dp),
            ) {
                if (groups.upcoming.isNotEmpty()) {
                    ScheduleCardSection(
                        title = stringResource(R.string.schedule_card_section_upcoming),
                        schedules = groups.upcoming,
                        nowMillis = nowMillis,
                        isChinese = isChinese,
                    )
                }
                if (groups.paused.isNotEmpty()) {
                    ScheduleCardSection(
                        title = stringResource(R.string.schedule_card_section_paused),
                        schedules = groups.paused,
                        nowMillis = nowMillis,
                        isChinese = isChinese,
                    )
                }
            }
        }
    }
}

@Composable
private fun ScheduleCardSection(
    title: String,
    schedules: List<ScheduleEntry>,
    nowMillis: Long,
    isChinese: Boolean,
) {
    Column(modifier = Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(9.dp)) {
        ScheduleSectionHeader(title = title, count = schedules.size)
        Column(modifier = Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            for (schedule in schedules) {
                ScheduleTaskCard(
                    schedule = schedule,
                    nowMillis = nowMillis,
                    isChinese = isChinese,
                )
            }
        }
    }
}

@Composable
private fun ScheduleSectionHeader(title: String, count: Int, modifier: Modifier = Modifier) {
    val palette = schedulePalette()
    Row(
        modifier = modifier.fillMaxWidth().padding(horizontal = 2.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Text(
            text = title,
            fontSize = 12.sp,
            fontWeight = FontWeight.SemiBold,
            letterSpacing = 0.4.sp,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        Box(
            modifier = Modifier
                .defaultMinSize(minWidth = 20.dp)
                .height(20.dp)
                .clip(RoundedCornerShape(50))
                .background(palette.field),
            contentAlignment = Alignment.Center,
        ) {
            Text(
                text = count.toString(),
                fontSize = 10.5.sp,
                fontWeight = FontWeight.Medium,
                color = palette.tertiary,
                style = TextStyle(fontFeatureSettings = "tnum"),
                modifier = Modifier.padding(horizontal = 5.dp),
            )
        }
    }
}

@Composable
internal fun rememberIsChineseLocale(): Boolean {
    val configuration = LocalConfiguration.current
    return configuration.locales[0].language.lowercase().startsWith("zh")
}

private fun scheduleIcon(name: String, build: ImageVector.Builder.() -> Unit): ImageVector =
    ImageVector.Builder(
        name = name,
        defaultWidth = 24.dp,
        defaultHeight = 24.dp,
        viewportWidth = 24f,
        viewportHeight = 24f,
    ).apply(build).build()

private fun ImageVector.Builder.strokePath(
    build: androidx.compose.ui.graphics.vector.PathBuilder.() -> Unit,
) {
    path(
        stroke = SolidColor(Color.Black),
        strokeLineWidth = 1.9f,
        strokeLineCap = StrokeCap.Round,
        strokeLineJoin = StrokeJoin.Round,
        pathBuilder = build,
    )
}

private fun androidx.compose.ui.graphics.vector.PathBuilder.circlePath(cx: Float, cy: Float, r: Float) {
    val k = r * 0.5523f
    moveTo(cx, cy - r)
    curveTo(cx + k, cy - r, cx + r, cy - k, cx + r, cy)
    curveTo(cx + r, cy + k, cx + k, cy + r, cx, cy + r)
    curveTo(cx - k, cy + r, cx - r, cy + k, cx - r, cy)
    curveTo(cx - r, cy - k, cx - k, cy - r, cx, cy - r)
    close()
}

internal val ScheduleClockIcon: ImageVector by lazy {
    scheduleIcon("ScheduleClock") {
        strokePath {
            circlePath(12f, 12f, 10f)
            moveTo(12f, 6f)
            verticalLineTo(12f)
            lineTo(16f, 14f)
        }
    }
}

internal val ScheduleCheckCircleIcon: ImageVector by lazy {
    scheduleIcon("ScheduleCheckCircle") {
        strokePath {
            circlePath(12f, 12f, 10f)
            moveTo(16f, 9f)
            lineTo(10.5f, 14.5f)
            lineTo(8f, 12f)
        }
    }
}

internal val ScheduleChevronDownIcon: ImageVector by lazy {
    scheduleIcon("ScheduleChevronDown") {
        strokePath {
            moveTo(6f, 9f)
            lineTo(12f, 15f)
            lineTo(18f, 9f)
        }
    }
}

internal val ScheduleSparklesIcon: ImageVector by lazy {
    scheduleIcon("ScheduleSparkles") {
        strokePath {
            moveTo(11f, 2f)
            quadTo(11.8f, 10.2f, 20f, 11f)
            quadTo(11.8f, 11.8f, 11f, 20f)
            quadTo(10.2f, 11.8f, 2f, 11f)
            quadTo(10.2f, 10.2f, 11f, 2f)
            close()
            moveTo(19.5f, 2f)
            lineTo(19.5f, 6f)
            moveTo(17.5f, 4f)
            lineTo(21.5f, 4f)
            circlePath(4f, 20f, 1.5f)
        }
    }
}
