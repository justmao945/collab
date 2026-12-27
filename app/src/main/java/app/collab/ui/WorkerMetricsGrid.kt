package app.collab.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import app.collab.R
import app.collab.model.WorkerMetrics
import app.collab.model.WorkerSnapshot
import kotlinx.coroutines.delay

private data class WorkerMetricCell(
    val label: String,
    val value: String,
    val tag: String,
    val wide: Boolean = false,
)

/** Craft-style metric grid: real usage first (Context/Speed/Tokens/Cache/Requests), then job data. */
@Composable
internal fun WorkerMetricGrid(
    worker: WorkerSnapshot,
    projectName: String,
    profileName: String,
) {
    val running = worker.status == "running"
    val now = rememberElapsedNow(running)
    val cells = listOf(
        WorkerMetricCell(
            label = stringResource(R.string.worker_metric_context),
            value = WorkerMetrics.contextText(worker.usage, worker.contextWindow),
            tag = "worker_detail_context",
            wide = true,
        ),
        WorkerMetricCell(
            label = stringResource(R.string.worker_metric_elapsed),
            value = WorkerMetrics.elapsedText(worker.startedAt, worker.finishedAt, running, now),
            tag = "worker_detail_elapsed",
        ),
        WorkerMetricCell(
            label = stringResource(R.string.worker_metric_speed),
            value = WorkerMetrics.speedText(worker.usage),
            tag = "worker_detail_speed",
        ),
        WorkerMetricCell(
            label = stringResource(R.string.worker_metric_tokens_in_out),
            value = WorkerMetrics.tokensText(worker.usage),
            tag = "worker_detail_tokens",
        ),
        WorkerMetricCell(
            label = stringResource(R.string.worker_metric_cache_hit),
            value = WorkerMetrics.cacheHitText(worker.usage),
            tag = "worker_detail_cache",
        ),
        WorkerMetricCell(
            label = stringResource(R.string.worker_metric_requests),
            value = WorkerMetrics.requestsText(worker.usage),
            tag = "worker_detail_requests",
        ),
        WorkerMetricCell(
            label = stringResource(R.string.worker_metric_web_requests),
            value = WorkerMetrics.UNAVAILABLE,
            tag = "worker_detail_web_requests",
        ),
        WorkerMetricCell(
            label = stringResource(R.string.worker_metric_cost),
            value = WorkerMetrics.UNAVAILABLE,
            tag = "worker_detail_cost",
            wide = true,
        ),
        WorkerMetricCell(
            label = stringResource(R.string.worker_field_turn),
            value = worker.turn.toString(),
            tag = "worker_detail_turn",
        ),
        WorkerMetricCell(
            label = stringResource(R.string.worker_metric_changed_paths),
            value = worker.changedPaths.size.toString(),
            tag = "worker_detail_changed_count",
        ),
        WorkerMetricCell(
            label = stringResource(R.string.worker_field_project),
            value = projectName,
            tag = "worker_detail_project",
        ),
        WorkerMetricCell(
            label = stringResource(R.string.worker_field_profile),
            value = profileName,
            tag = "worker_detail_profile",
        ),
        WorkerMetricCell(
            label = stringResource(R.string.worker_metric_test_evidence),
            value = worker.testEvidence.size.toString(),
            tag = "worker_detail_tests_count",
        ),
        WorkerMetricCell(
            label = stringResource(R.string.worker_metric_updated),
            value = formatWorkerTime(worker.updatedAt),
            tag = "worker_detail_updated",
        ),
    )
    Column(modifier = Modifier.fillMaxWidth()) {
        var index = 0
        while (index < cells.size) {
            val first = cells[index]
            if (first.wide) {
                WorkerMetricItem(first, Modifier.fillMaxWidth())
                index += 1
            } else {
                val second = cells.getOrNull(index + 1)?.takeIf { !it.wide }
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(16.dp),
                ) {
                    WorkerMetricItem(first, Modifier.weight(1f))
                    if (second != null) {
                        WorkerMetricItem(second, Modifier.weight(1f))
                    }
                }
                index += if (second != null) 2 else 1
            }
        }
    }
}

@Composable
private fun WorkerMetricItem(cell: WorkerMetricCell, modifier: Modifier) {
    Column(
        modifier = modifier.padding(top = 7.dp),
        verticalArrangement = Arrangement.spacedBy(1.dp),
    ) {
        Text(
            text = cell.label,
            style = MaterialTheme.typography.labelSmall,
            fontSize = 10.5.sp,
            fontWeight = FontWeight.SemiBold,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        Text(
            text = cell.value,
            style = MaterialTheme.typography.bodySmall,
            fontSize = 12.5.sp,
            lineHeight = 18.sp,
            fontWeight = FontWeight.SemiBold,
            color = MaterialTheme.colorScheme.onSurface,
            maxLines = 2,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.testTag(cell.tag),
        )
        Hairline(Modifier.padding(top = 7.dp))
    }
}

@Composable
private fun rememberElapsedNow(active: Boolean): Long {
    var now by remember(active) { mutableLongStateOf(System.currentTimeMillis()) }
    LaunchedEffect(active) {
        if (!active) return@LaunchedEffect
        while (true) {
            now = System.currentTimeMillis()
            delay(1_000L)
        }
    }
    return now
}
