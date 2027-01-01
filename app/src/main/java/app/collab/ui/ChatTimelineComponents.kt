package app.collab.ui

import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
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
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import app.collab.R
import app.collab.TimelineItem
import app.collab.data.ChatStore
import app.collab.director.DirectorPhase
import app.collab.model.WorkerDisplay
import app.collab.model.WorkerSummary
import app.collab.showsStatusBar
import dev.chrisbanes.haze.HazeState
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.isActive


@Composable
internal fun EmptyChatState(modifier: Modifier = Modifier) {
    Column(
        modifier = modifier
            .padding(horizontal = 32.dp, vertical = 24.dp)
            .testTag("empty_state"),
        verticalArrangement = Arrangement.Center,
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        CollabMark(size = 64.dp)
        Spacer(Modifier.height(18.dp))
        Text(
            text = stringResource(R.string.welcome_title),
            style = MaterialTheme.typography.headlineSmall,
            fontSize = 26.sp,
            lineHeight = 32.sp,
            letterSpacing = (-0.3).sp,
            fontWeight = FontWeight.SemiBold,
            color = MaterialTheme.colorScheme.onBackground,
        )
        Spacer(Modifier.height(8.dp))
        Text(
            text = stringResource(R.string.welcome_message),
            style = MaterialTheme.typography.bodyMedium,
            fontSize = 14.5.sp,
            lineHeight = 22.sp,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            textAlign = TextAlign.Center,
        )
    }
}

@Composable
internal fun TimelineRow(
    item: TimelineItem,
    worker: WorkerSummary?,
    workerNodeId: String? = null,
    workerNodeLabel: String? = null,
    onOpenWorker: (String, String?) -> Unit,
    onRetry: (String) -> Unit = {},
    hazeState: HazeState? = null,
    glassReduced: Boolean = false,
) {
    when (item.role) {
        ChatStore.ROLE_USER -> UserBubble(item, hazeState, glassReduced)
        ChatStore.ROLE_TASK -> TaskCard(
            item, worker, workerNodeId, workerNodeLabel, onOpenWorker, hazeState, glassReduced,
        )
        ChatStore.ROLE_EVENT -> WorkerEventRow(item)
        else -> AssistantRow(item, onRetry, hazeState, glassReduced)
    }
}

/** Subtle system/event row for an accepted worker completion notice (name only, no payload). */
@Composable
private fun WorkerEventRow(item: TimelineItem) {
    Box(
        modifier = Modifier
            .fillMaxWidth()
            .testTag("timeline_worker_event"),
        contentAlignment = Alignment.Center,
    ) {
        Text(
            text = stringResource(R.string.timeline_worker_completion, item.content),
            style = MaterialTheme.typography.labelSmall,
            fontSize = 12.sp,
            lineHeight = 16.sp,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            textAlign = TextAlign.Center,
        )
    }
}

@Composable
private fun UserBubble(item: TimelineItem, hazeState: HazeState?, glassReduced: Boolean) {
    val palette = LocalCollabColors.current
    val spec = GlassSpec.forStreaming(
        GlassSpec.userBubble(isSystemInDarkTheme(), palette.userBubble),
        glassReduced,
    )
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .testTag("timeline_user"),
        horizontalAlignment = Alignment.End,
    ) {
        if (item.kind == ChatStore.KIND_SCHEDULE) {
            NodeBadge(
                label = stringResource(R.string.schedule_badge, item.title.orEmpty()),
                modifier = Modifier
                    .padding(bottom = 4.dp)
                    .testTag("timeline_schedule_badge"),
            )
        }
        GlassCard(
            hazeState = hazeState,
            spec = spec,
            shape = RoundedCornerShape(
                topStart = 20.dp,
                topEnd = 20.dp,
                bottomEnd = 6.dp,
                bottomStart = 20.dp,
            ),
            border = false,
            modifier = Modifier
                .align(Alignment.End)
                .widthIn(max = 296.dp),
        ) {
            Text(
                text = item.content,
                style = MaterialTheme.typography.bodyLarge,
                fontSize = 15.sp,
                lineHeight = 23.sp,
                color = palette.onUserBubble,
                modifier = Modifier.padding(horizontal = 15.dp, vertical = 10.dp),
            )
        }
    }
}

@Composable
private fun AssistantRow(
    item: TimelineItem,
    onRetry: (String) -> Unit,
    hazeState: HazeState?,
    glassReduced: Boolean,
) {
    val dark = isSystemInDarkTheme()
    val errorSpec = GlassSpec.forStreaming(
        GlassSpec.error(dark, MaterialTheme.colorScheme.errorContainer),
        glassReduced,
    )
    val hasBody = when (item.status) {
        ChatStore.STATUS_ERROR_NO_KEY, ChatStore.STATUS_ERROR, ChatStore.STATUS_STOPPED -> true
        else -> item.content.isNotBlank()
    }
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .padding(top = 4.dp, bottom = 12.dp)
            .testTag("timeline_assistant"),
    ) {
        AssistantMessageHeader()
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 16.dp)
                .then(
                    when {
                        !hasBody -> Modifier
                        item.activePhase == null -> Modifier.padding(top = 4.dp)
                        else -> Modifier.padding(top = 8.dp)
                    },
                ),
        ) {
            when {
                item.status == ChatStore.STATUS_ERROR_NO_KEY -> ErrorMessage(
                    text = stringResource(R.string.error_no_api_key),
                    spec = errorSpec,
                    hazeState = hazeState,
                )

                item.status == ChatStore.STATUS_ERROR -> ErrorMessage(
                    text = if (item.content.isBlank()) {
                        stringResource(R.string.message_error_generic)
                    } else {
                        stringResource(R.string.message_error_label, item.content)
                    },
                    spec = errorSpec,
                    hazeState = hazeState,
                )

                item.status == ChatStore.STATUS_STOPPED -> {
                    if (item.content.isNotBlank()) {
                        MarkdownText(
                            markdown = item.content,
                            color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.72f),
                        )
                    }
                    Text(
                        text = stringResource(R.string.message_stopped),
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }

                else -> if (item.content.isNotBlank()) {
                    MarkdownText(
                        markdown = item.content,
                        color = MaterialTheme.colorScheme.onSurface,
                        fontSize = 15.sp,
                        streaming = item.streaming,
                        tag = if (item.streaming) "assistant_stream_text" else "markdown_text",
                    )
                }
            }
            item.activePhase?.let { phase ->
                if (showsStatusBar(phase, hasBody)) {
                    if (hasBody) Spacer(Modifier.height(8.dp))
                    DirectorActivityIndicator(
                        phase,
                        if (hasBody) Modifier else Modifier.padding(top = 8.dp),
                    )
                }
            }
        }
        RetryRow(item, onRetry)
    }
}

@Composable
private fun TaskCard(
    item: TimelineItem,
    worker: WorkerSummary?,
    workerNodeId: String?,
    workerNodeLabel: String?,
    onOpenWorker: (String, String?) -> Unit,
    hazeState: HazeState?,
    glassReduced: Boolean,
) {
    val workerId = item.refId
    val title = worker?.let { WorkerDisplay.title(it) }?.takeIf { it.isNotBlank() }
        ?: item.title?.takeIf { it.isNotBlank() }
        ?: workerId
        ?: stringResource(R.string.task_card_title)
    val status = worker?.status ?: item.status
    val activity = worker?.currentActivity?.takeIf { it.isNotBlank() }
    val error = worker?.error?.takeIf { it.isNotBlank() }
    val tier = worker?.let { WorkerCardLogic.tier(it) }
    val spec = GlassSpec.forStreaming(GlassSpec.card(isSystemInDarkTheme()), glassReduced)
    // Legacy persisted task rows can contain old brief/result in item.content; always ignore it.
    val summary = when {
        error != null -> stringResource(R.string.worker_error_label, error)
        worker != null && activity != null -> activity
        worker != null -> "${WorkerDisplay.projectName(worker)} · ${WorkerDisplay.profileName(worker)}"
        else -> ""
    }
    val shape = RoundedCornerShape(18.dp)
    val clickableModifier = if (workerId != null) {
        Modifier.clickable(role = Role.Button) { onOpenWorker(workerId, workerNodeId) }
    } else {
        Modifier
    }
    GlassCard(
        hazeState = hazeState,
        spec = spec,
        shape = shape,
        modifier = Modifier
            .fillMaxWidth()
            .then(clickableModifier)
            .testTag("timeline_task"),
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 16.dp, vertical = 12.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(11.dp),
        ) {
            TierIcon(tier = tier, size = 40.dp)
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
                        style = MaterialTheme.typography.titleSmall,
                        fontWeight = FontWeight.SemiBold,
                        color = MaterialTheme.colorScheme.onSurface,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f),
                    )
                    WorkerStatusPill(status = status)
                }
                if (!workerNodeLabel.isNullOrBlank()) {
                    NodeBadge(
                        label = workerNodeLabel,
                        modifier = Modifier.testTag("timeline_task_node_${workerId.orEmpty()}"),
                    )
                }
                if (worker != null) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        WorkerTierChip(tier = tier)
                        WorkerPhaseChip(worker = worker)
                    }
                    WorkerMetricsLine(worker = worker)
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
                    )
                }
            }
            if (workerId != null) {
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

