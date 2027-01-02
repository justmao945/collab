package app.collab.ui

import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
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
import app.collab.TimelineItem
import app.collab.director.DirectorActivityInfo
import app.collab.director.DirectorPhase
import app.collab.formatDirectorStatus
import app.collab.formatToolActivityLabel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive

/** Shared with AssistantRow's MarkdownText so the status line always matches body size. */
internal val ASSISTANT_TEXT_FONT_SIZE = 15.sp

@Composable
internal fun DirectorActivityIndicator(
    phase: DirectorPhase,
    modifier: Modifier = Modifier,
    activityInfo: DirectorActivityInfo? = null,
    clock: () -> Long = System::currentTimeMillis,
) {
    val timerBase = when (phase) {
        DirectorPhase.TOOL_CALLING -> activityInfo?.toolStartedAt?.takeIf { it > 0 }
            ?: activityInfo?.phaseStartedAt ?: 0L
        else -> activityInfo?.phaseStartedAt ?: 0L
    }
    var nowMs by remember(phase, timerBase) { mutableLongStateOf(clock()) }
    LaunchedEffect(phase, timerBase, clock) {
        while (isActive) {
            nowMs = clock()
            delay(1_000L)
        }
    }
    val elapsedSeconds = if (timerBase > 0L) ((nowMs - timerBase).coerceAtLeast(0L) / 1_000L) else 0L
    val statusText = formatDirectorStatus(
        phase = phase,
        label = stringResource(directorPhaseLabel(phase)),
        elapsedText = stringResource(R.string.status_elapsed_seconds, elapsedSeconds),
        speedText = stringResource(R.string.status_token_speed, activityInfo?.tokensPerSecond ?: 0),
        toolLabel = formatToolActivityLabel(
            name = activityInfo?.toolName,
            index = activityInfo?.toolIndex ?: 0,
            count = activityInfo?.toolCount ?: 0,
        ),
    )
    Row(
        modifier = modifier
            .heightIn(min = 24.dp)
            .testTag("assistant_activity"),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        ProgressRing(
            progress = null,
            indeterminate = true,
            modifier = Modifier
                .size(16.dp)
                .testTag("assistant_activity_animation"),
            strokeWidth = 2.dp,
            valueColor = MaterialTheme.colorScheme.primary,
            active = true,
        )
        Spacer(Modifier.width(8.dp))
        Text(
            text = statusText,
            style = MaterialTheme.typography.bodyLarge.copy(fontFeatureSettings = "tnum"),
            fontSize = ASSISTANT_TEXT_FONT_SIZE,
            lineHeight = 23.sp,
            fontWeight = FontWeight.Normal,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            maxLines = 2,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.weight(1f).testTag("assistant_activity_status"),
        )
    }
}

private fun directorPhaseLabel(phase: DirectorPhase): Int = when (phase) {
    DirectorPhase.THINKING -> R.string.director_thinking
    DirectorPhase.RESPONDING -> R.string.director_responding
    DirectorPhase.TOOL_CALLING -> R.string.director_calling_tools
}

@Composable
internal fun RetryRow(item: TimelineItem, onRetry: (String) -> Unit) {
    if (item.id.startsWith("error:worker:") || item.id == "error:context") return
    if (!item.id.startsWith("error:")) return
    val description = stringResource(R.string.director_retry_description)
    TextButton(
        onClick = { onRetry(item.id.removePrefix("error:")) },
        modifier = Modifier
            .testTag("timeline_retry")
            .semantics { contentDescription = description },
    ) {
        Text(
            text = stringResource(R.string.director_retry_action),
            style = MaterialTheme.typography.labelLarge,
            color = MaterialTheme.colorScheme.primary,
            fontWeight = FontWeight.SemiBold,
        )
    }
}

@Composable
internal fun ErrorMessage(text: String, spec: GlassSpec) {
    GlassCard(
        spec = spec,
        shape = RoundedCornerShape(14.dp),
        modifier = Modifier.fillMaxWidth(),
    ) {
        Text(
            text = text,
            style = MaterialTheme.typography.bodyMedium,
            fontSize = 14.sp,
            lineHeight = 21.sp,
            color = MaterialTheme.colorScheme.onErrorContainer,
            modifier = Modifier.padding(horizontal = 16.dp, vertical = 12.dp),
        )
    }
}
