package app.collab.ui

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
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
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import app.collab.R
import app.collab.model.WorkerDisplay
import app.collab.model.WorkerSummary

@Composable
internal fun WorkerCard(
    worker: WorkerSummary,
    onOpen: () -> Unit,
    nodeLabel: String? = null,
) {
    val tier = WorkerCardLogic.tier(worker)
    val title = WorkerDisplay.title(worker)
    val meta = WorkerDisplay.cardMeta(worker)
    val error = worker.error?.takeIf { it.isNotBlank() }
    val summary = if (error != null) stringResource(R.string.worker_error_label, error) else meta
    Surface(
        modifier = Modifier
            .fillMaxWidth()
            .testTag("worker_card_${worker.id}"),
        shape = RoundedCornerShape(18.dp),
        color = MaterialTheme.colorScheme.surface,
        border = BorderStroke(1.dp, LocalCollabColors.current.cardBorder),
        tonalElevation = 0.dp,
        shadowElevation = 0.dp,
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .heightIn(min = 48.dp)
                .testTag("worker_card_open_${worker.id}")
                .clickable(role = Role.Button, onClick = onOpen)
                .padding(horizontal = 14.dp, vertical = 12.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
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
                    fontSize = 14.5.sp,
                    lineHeight = 20.sp,
                    fontWeight = FontWeight.SemiBold,
                    color = MaterialTheme.colorScheme.onSurface,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f),
                )
                Icon(
                    painter = painterResource(R.drawable.ic_chevron_right),
                    contentDescription = null,
                    tint = LocalCollabColors.current.chevron,
                    modifier = Modifier.size(18.dp),
                )
            }
            if (summary.isNotBlank() || !nodeLabel.isNullOrBlank()) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .testTag("worker_card_meta_row_${worker.id}"),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    if (!nodeLabel.isNullOrBlank()) {
                        NodeBadge(
                            label = nodeLabel,
                            modifier = Modifier.testTag("worker_card_node_${worker.id}"),
                        )
                    }
                    if (summary.isNotBlank()) {
                        Text(
                            text = summary,
                            style = MaterialTheme.typography.bodySmall,
                            fontSize = 12.5.sp,
                            lineHeight = 18.sp,
                            color = if (error != null) {
                                MaterialTheme.colorScheme.error
                            } else {
                                MaterialTheme.colorScheme.onSurfaceVariant
                            },
                            maxLines = 2,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier
                                .weight(1f)
                                .testTag("worker_card_meta_${worker.id}"),
                        )
                    }
                }
            }
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                WorkerTierChip(tier = tier)
                WorkerPhaseChip(worker = worker)
                if (worker.counts.resourceCount > 0) {
                    Text(
                        text = stringResource(R.string.resources_card_badge, worker.counts.resourceCount),
                        fontSize = 11.sp,
                        fontWeight = FontWeight.Medium,
                        color = MaterialTheme.colorScheme.primary,
                        maxLines = 1,
                        modifier = Modifier
                            .clip(RoundedCornerShape(8.dp))
                            .background(MaterialTheme.colorScheme.primary.copy(alpha = 0.12f))
                            .padding(horizontal = 7.dp, vertical = 2.dp)
                            .testTag("worker_card_resources_${worker.id}"),
                    )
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

