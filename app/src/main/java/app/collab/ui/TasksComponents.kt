package app.collab.ui

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import app.collab.R
import app.collab.model.WorkerSummary

@Composable
internal fun SummaryRing(
    percent: Int?,
    active: Boolean,
) {
    val accent = if (!active && percent == null) {
        workerStatusColor("idle")
    } else {
        MaterialTheme.colorScheme.primary
    }
    val success = workerStatusColor("idle")
    Box(
        modifier = Modifier.size(62.dp),
        contentAlignment = Alignment.Center,
    ) {
        if (percent != null) {
            val track = MaterialTheme.colorScheme.surfaceVariant
            val fill = if (percent >= 100) success else accent
            Canvas(modifier = Modifier.fillMaxSize()) {
                val stroke = 5.dp.toPx()
                val radius = (size.minDimension - stroke) / 2f
                drawCircle(color = track, radius = radius, style = Stroke(width = stroke))
                if (percent > 0) {
                    drawArc(
                        color = fill,
                        startAngle = -90f,
                        sweepAngle = 360f * percent.coerceIn(0, 100) / 100f,
                        useCenter = false,
                        style = Stroke(width = stroke, cap = StrokeCap.Round),
                    )
                }
            }
            Text(
                text = "$percent%",
                style = MaterialTheme.typography.labelLarge,
                fontSize = 13.5.sp,
                fontWeight = FontWeight.Bold,
                color = MaterialTheme.colorScheme.onSurface,
            )
        } else {
            Box(
                modifier = Modifier
                    .size(62.dp)
                    .clip(RoundedCornerShape(21.dp))
                    .background(
                        Brush.linearGradient(
                            if (active) {
                                listOf(Color(0xFF8077FF), Color(0xFF5A50E2))
                            } else {
                                listOf(Color(0xFF43AF79), Color(0xFF2F9962))
                            },
                        ),
                    ),
                contentAlignment = Alignment.Center,
            ) {
                Text(
                    text = if (active) "✦" else "✓",
                    style = MaterialTheme.typography.titleLarge,
                    fontSize = 25.sp,
                    fontWeight = FontWeight.Bold,
                    color = Color.White,
                )
            }
        }
    }
}

@Composable
internal fun PlanGlyph(color: Color, modifier: Modifier = Modifier) {
    Canvas(modifier = modifier) {
        val stroke = size.width * 0.1f
        for (index in 0 until 3) {
            val y = size.height * (0.24f + index * 0.26f)
            drawCircle(color = color, radius = stroke * 0.7f, center = Offset(size.width * 0.14f, y))
            drawLine(
                color = color,
                start = Offset(size.width * 0.34f, y),
                end = Offset(size.width * 0.9f, y),
                strokeWidth = stroke,
                cap = StrokeCap.Round,
            )
        }
    }
}

@Composable
internal fun PlanStateMark(done: Boolean, modifier: Modifier = Modifier) {
    val color = if (done) workerStatusColor("idle") else MaterialTheme.colorScheme.outline
    Canvas(modifier = modifier) {
        val w = size.width
        val h = size.height
        if (done) {
            drawCircle(color = color.copy(alpha = 0.16f), radius = size.minDimension / 2f)
            val stroke = w * 0.11f
            drawLine(
                color = color,
                start = Offset(w * 0.27f, h * 0.52f),
                end = Offset(w * 0.45f, h * 0.69f),
                strokeWidth = stroke,
                cap = StrokeCap.Round,
            )
            drawLine(
                color = color,
                start = Offset(w * 0.45f, h * 0.69f),
                end = Offset(w * 0.75f, h * 0.34f),
                strokeWidth = stroke,
                cap = StrokeCap.Round,
            )
        } else {
            drawCircle(
                color = color.copy(alpha = 0.8f),
                radius = size.minDimension * 0.32f,
                style = Stroke(width = w * 0.1f),
            )
            drawCircle(color = color.copy(alpha = 0.8f), radius = size.minDimension * 0.09f)
        }
    }
}

@Composable
internal fun WorkerCard(
    worker: WorkerSummary,
    onOpen: () -> Unit,
    nodeLabel: String? = null,
) {
    val statusColor = workerStatusColor(worker.status)
    val running = worker.status == "running"
    val shape = RoundedCornerShape(23.dp)
    val title = worker.name.ifBlank { worker.id }
    Surface(
        modifier = Modifier
            .fillMaxWidth()
            .testTag("worker_card_${worker.id}"),
        shape = shape,
        color = MaterialTheme.colorScheme.surface,
        border = BorderStroke(
            1.dp,
            if (running) statusColor.copy(alpha = 0.28f) else LocalCollabColors.current.cardBorder,
        ),
        tonalElevation = 0.dp,
        shadowElevation = 1.dp,
    ) {
        Box(
            modifier = Modifier.background(
                if (running) {
                    Brush.linearGradient(listOf(statusColor.copy(alpha = 0.10f), Color.Transparent))
                } else {
                    SolidColor(Color.Transparent)
                },
            ),
        ) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .heightIn(min = 64.dp)
                    .testTag("worker_card_open_${worker.id}")
                    .clickable(role = Role.Button, onClick = onOpen)
                    .padding(start = 14.dp, end = 13.dp, top = 13.dp, bottom = 13.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                TierIcon(tier = WorkerCardLogic.tier(worker), size = 48.dp)
                Column(
                    modifier = Modifier.weight(1f),
                    verticalArrangement = Arrangement.spacedBy(3.dp),
                ) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        Text(
                            text = title,
                            style = MaterialTheme.typography.bodyLarge,
                            fontSize = 16.sp,
                            fontWeight = FontWeight.SemiBold,
                            color = MaterialTheme.colorScheme.onSurface,
                            modifier = Modifier.weight(1f),
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                        WorkerStatusPill(status = worker.status)
                    }
                    if (!nodeLabel.isNullOrBlank()) {
                        NodeBadge(
                            label = nodeLabel,
                            modifier = Modifier.testTag("worker_card_node_${worker.id}"),
                        )
                    }
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        WorkerTierChip(tier = WorkerCardLogic.tier(worker))
                        WorkerPhaseChip(worker = worker)
                    }
                    WorkerMetricsLine(worker = worker)
                }
                Icon(
                    painter = painterResource(R.drawable.ic_chevron_right),
                    contentDescription = null,
                    tint = LocalCollabColors.current.chevron,
                    modifier = Modifier.size(18.dp),
                )
            }
        }
    }
}

@Composable
internal fun TaskHistoryPager(
    page: Int,
    pageCount: Int,
    onPrev: () -> Unit,
    onNext: () -> Unit,
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(top = 2.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        PagerButton(
            text = stringResource(R.string.tasks_summary_prev),
            enabled = page > 1,
            onClick = onPrev,
            testTag = "tasks_history_prev",
            modifier = Modifier.weight(1f),
        )
        Text(
            text = stringResource(R.string.tasks_summary_page, page, pageCount),
            style = MaterialTheme.typography.labelSmall,
            fontSize = 11.5.sp,
            fontWeight = FontWeight.SemiBold,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.testTag("tasks_history_page"),
        )
        PagerButton(
            text = stringResource(R.string.tasks_summary_next),
            enabled = page < pageCount,
            onClick = onNext,
            testTag = "tasks_history_next",
            modifier = Modifier.weight(1f),
        )
    }
}

@Composable
private fun PagerButton(
    text: String,
    enabled: Boolean,
    onClick: () -> Unit,
    testTag: String,
    modifier: Modifier = Modifier,
) {
    OutlinedButton(
        onClick = onClick,
        enabled = enabled,
        modifier = modifier.heightIn(min = 40.dp).testTag(testTag),
        shape = RoundedCornerShape(13.dp),
        border = BorderStroke(
            1.dp,
            if (enabled) {
                LocalCollabColors.current.cardBorder
            } else {
                LocalCollabColors.current.cardBorder.copy(alpha = 0.5f)
            },
        ),
        colors = ButtonDefaults.outlinedButtonColors(
            containerColor = MaterialTheme.colorScheme.surface,
            contentColor = MaterialTheme.colorScheme.primary,
            disabledContentColor = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.5f),
        ),
        contentPadding = PaddingValues(horizontal = 10.dp),
    ) {
        Text(
            text = text,
            style = MaterialTheme.typography.labelMedium,
            fontSize = 12.sp,
            fontWeight = FontWeight.SemiBold,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
    }
}

