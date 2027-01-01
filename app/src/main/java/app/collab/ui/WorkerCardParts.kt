package app.collab.ui

import androidx.annotation.StringRes
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import app.collab.R
import app.collab.model.ChildAgentTier
import app.collab.model.WorkerMetrics
import app.collab.model.WorkerSummary
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive

/** Worker phase shown on task cards; explicit [WorkerSummary.phase] wins over status inference. */
internal enum class WorkerPhase(@StringRes val labelRes: Int) {
    WAITING(R.string.worker_phase_waiting),
    THINKING(R.string.worker_phase_thinking),
    WORKING(R.string.worker_phase_working),
    COMPLETED(R.string.worker_phase_completed),
    FAILED(R.string.worker_phase_failed),
}

/** Pure worker-card derivations kept free of Compose so they stay JVM unit-testable. */
internal object WorkerCardLogic {
    fun tier(worker: WorkerSummary): ChildAgentTier? =
        ChildAgentTier.resolve(worker.tier ?: worker.profileId, worker.profileId)

    fun phase(worker: WorkerSummary): WorkerPhase {
        val explicit = when (worker.phase?.trim()?.lowercase()) {
            "thinking" -> WorkerPhase.THINKING
            "working" -> WorkerPhase.WORKING
            "waiting" -> WorkerPhase.WAITING
            else -> null
        }
        if (explicit != null) return explicit
        return when (worker.status) {
            "queued" -> WorkerPhase.WAITING
            "running" -> if (worker.currentActivity.isBlank()) WorkerPhase.THINKING else WorkerPhase.WORKING
            "idle" -> WorkerPhase.COMPLETED
            else -> WorkerPhase.FAILED
        }
    }

    fun elapsedMs(worker: WorkerSummary, nowMs: Long): Long = when (worker.status) {
        "queued" -> 0L
        "running" -> if (worker.startedAt > 0L) nowMs - worker.startedAt else worker.elapsedMs
        else -> worker.elapsedMs
    }.coerceAtLeast(0L)

    fun elapsedText(worker: WorkerSummary, nowMs: Long): String =
        WorkerMetrics.elapsedText(elapsedMs(worker, nowMs))
}

/** Shared tier glyph: small/good/slow icon in a tinted rounded container, neutral when unknown. */
@Composable
internal fun TierIcon(
    tier: ChildAgentTier?,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    size: Dp = 40.dp,
) {
    val accent = tier?.let { tierAccent(it) } ?: MaterialTheme.colorScheme.onSurfaceVariant
    val muted = MaterialTheme.colorScheme.onSurfaceVariant
    val active = tier != null && enabled
    val iconRes = tier?.let { tierIconRes(it) } ?: R.drawable.ic_children
    Box(
        modifier = modifier
            .size(size)
            .clip(RoundedCornerShape(size * 0.325f))
            .background(
                if (active) accent.copy(alpha = 0.13f) else muted.copy(alpha = 0.10f),
            )
            .testTag("worker_tier_icon_${tier?.id ?: "unknown"}"),
        contentAlignment = Alignment.Center,
    ) {
        Icon(
            painter = painterResource(iconRes),
            contentDescription = null,
            tint = if (active) accent else muted.copy(alpha = 0.55f),
            modifier = Modifier.size(size * 0.55f),
        )
    }
}

@Composable
internal fun WorkerTierChip(
    tier: ChildAgentTier?,
    modifier: Modifier = Modifier,
) {
    val resolved = tier ?: return
    val accent = tierAccent(resolved)
    CollabStatusPill(
        text = resolved.label(),
        modifier = modifier.testTag("worker_tier_chip_${resolved.id}"),
        containerColor = accent.copy(alpha = 0.13f),
        contentColor = accent,
    )
}

@Composable
internal fun WorkerPhaseChip(
    worker: WorkerSummary,
    modifier: Modifier = Modifier,
) {
    val phase = WorkerCardLogic.phase(worker)
    val color = when (phase) {
        WorkerPhase.WAITING -> MaterialTheme.colorScheme.tertiary
        WorkerPhase.THINKING, WorkerPhase.WORKING -> MaterialTheme.colorScheme.primary
        WorkerPhase.COMPLETED -> LocalCollabColors.current.brandEnd
        WorkerPhase.FAILED -> MaterialTheme.colorScheme.error
    }
    CollabStatusPill(
        text = stringResource(phase.labelRes),
        modifier = modifier.testTag("worker_phase"),
        containerColor = color.copy(alpha = 0.14f),
        contentColor = color,
        leadingDot = true,
    )
}

/** Real speed and elapsed time only; live rows count from [WorkerSummary.startedAt]. */
@Composable
internal fun WorkerMetricsLine(
    worker: WorkerSummary,
    modifier: Modifier = Modifier,
) {
    val running = worker.status == "running"
    var nowMs by remember(worker.id) { mutableLongStateOf(System.currentTimeMillis()) }
    LaunchedEffect(running, worker.id, worker.startedAt) {
        if (!running) return@LaunchedEffect
        while (isActive) {
            nowMs = System.currentTimeMillis()
            delay(1_000L)
        }
    }
    val speed = WorkerMetrics.speedText(worker.usage)
    val elapsed = WorkerCardLogic.elapsedText(worker, nowMs)
    val parts = listOfNotNull(
        speed.takeIf { it != WorkerMetrics.UNAVAILABLE },
        elapsed.takeIf { it != WorkerMetrics.UNAVAILABLE },
    )
    if (parts.isEmpty()) return
    Text(
        text = parts.joinToString(" · "),
        style = MaterialTheme.typography.labelSmall,
        fontSize = 11.5.sp,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
        maxLines = 1,
        overflow = TextOverflow.Ellipsis,
        modifier = modifier.testTag("worker_card_metrics"),
    )
}
