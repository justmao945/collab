package app.collab.ui

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.clickable
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import app.collab.R
import app.collab.model.ACTIVE_WORKER_STATUSES
import app.collab.model.WorkerDisplay
import app.collab.model.WorkerSummary

@Composable
internal fun WorkerCard(
    worker: WorkerSummary,
    onOpen: () -> Unit,
    nodeLabel: String? = null,
) {
    val statusColor = workerStatusColor(worker.status)
    val running = worker.status == "running"
    val active = worker.status in ACTIVE_WORKER_STATUSES
    val tier = WorkerCardLogic.tier(worker)
    val title = WorkerDisplay.title(worker)
    val meta = WorkerDisplay.cardMeta(worker)
    val activity = worker.currentActivity.trim().takeIf { active && it.isNotBlank() }
    val baseSpec = GlassSpec.timelineTask(isSystemInDarkTheme())
    val spec = if (running) {
        baseSpec.copy(borderColor = statusColor.copy(alpha = 0.50f))
    } else {
        baseSpec
    }
    GlassCard(
        spec = spec,
        shape = RoundedCornerShape(18.dp),
        modifier = Modifier
            .fillMaxWidth()
            .testTag("worker_card_${worker.id}"),
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .heightIn(min = 64.dp)
                .testTag("worker_card_open_${worker.id}")
                .clickable(role = Role.Button, onClick = onOpen)
                .padding(horizontal = 14.dp, vertical = 12.dp),
            verticalArrangement = Arrangement.spacedBy(7.dp),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                TierIcon(tier = tier, size = 32.dp)
                Text(
                    text = title,
                    style = MaterialTheme.typography.titleSmall,
                    fontSize = 15.sp,
                    lineHeight = 21.sp,
                    fontWeight = FontWeight.SemiBold,
                    color = MaterialTheme.colorScheme.onSurface,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f),
                )
                WorkerStatusPill(status = worker.status)
                Icon(
                    painter = painterResource(R.drawable.ic_chevron_right),
                    contentDescription = null,
                    tint = LocalCollabColors.current.chevron,
                    modifier = Modifier.size(18.dp),
                )
            }
            if (meta.isNotBlank() || !nodeLabel.isNullOrBlank()) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    if (meta.isNotBlank()) {
                        Text(
                            text = meta,
                            style = MaterialTheme.typography.bodySmall,
                            fontSize = 12.sp,
                            lineHeight = 17.sp,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier
                                .weight(1f)
                                .testTag("worker_card_meta_${worker.id}"),
                        )
                    } else {
                        Spacer(Modifier.weight(1f))
                    }
                    if (!nodeLabel.isNullOrBlank()) {
                        NodeBadge(
                            label = nodeLabel,
                            modifier = Modifier.testTag("worker_card_node_${worker.id}"),
                        )
                    }
                }
            }
            if (activity != null) {
                Text(
                    text = activity,
                    style = MaterialTheme.typography.bodySmall,
                    fontSize = 12.5.sp,
                    lineHeight = 18.sp,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.testTag("worker_card_activity_${worker.id}"),
                )
            }
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                WorkerTierChip(tier = tier)
                if (active) {
                    WorkerPhaseChip(worker = worker)
                }
                Spacer(Modifier.weight(1f))
                WorkerMetricsLine(worker = worker)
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

