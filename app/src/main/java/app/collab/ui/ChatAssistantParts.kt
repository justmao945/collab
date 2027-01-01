package app.collab.ui

import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.CircularProgressIndicator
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
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import app.collab.R
import app.collab.StreamPacing
import app.collab.TimelineItem
import app.collab.director.DirectorPhase
import dev.chrisbanes.haze.HazeState
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.isActive

/**
 * Reveals streamed characters at a steady frame-paced cadence instead of exposing each network
 * burst as one large jump. Compose Text keeps live updates cheap; the completed reply switches to
 * the native Markwon renderer once the round settles.
 */
@Composable
internal fun SmoothStreamingText(
    text: String,
    modifier: Modifier = Modifier,
) {
    var revealed by rememberSaveable { mutableIntStateOf(0) }
    val latestText = rememberUpdatedState(text)
    LaunchedEffect(Unit) {
        var position = revealed.toFloat()
        var lastFrame = withFrameNanos { it }
        while (isActive) {
            val targetLength = latestText.value.length
            if (targetLength < position) position = targetLength.toFloat()
            if (position >= targetLength) {
                // Caught up: sleep until more text arrives instead of burning a frame every vsync.
                snapshotFlow { latestText.value.length }.first { it > position.toInt() }
                lastFrame = withFrameNanos { it }
                continue
            }
            val frame = withFrameNanos { it }
            val elapsedMs = ((frame - lastFrame) / 1_000_000L).coerceAtLeast(0L)
            lastFrame = frame
            val currentTarget = latestText.value.length
            if (currentTarget < position) position = currentTarget.toFloat()
            val next = StreamPacing.advance(position, currentTarget, elapsedMs)
            if (next != position) {
                position = next
                val shown = position.toInt().coerceIn(0, currentTarget)
                if (shown != revealed) revealed = shown
            }
        }
    }
    val visible = remember(text, revealed) {
        text.take(revealed.coerceIn(0, text.length))
    }
    val transition = rememberInfiniteTransition(label = "stream cursor")
    val cursorAlpha by transition.animateFloat(
        initialValue = 0.25f,
        targetValue = 0.9f,
        animationSpec = infiniteRepeatable(
            animation = tween(durationMillis = 700),
            repeatMode = RepeatMode.Reverse,
        ),
        label = "stream cursor alpha",
    )
    val primary = MaterialTheme.colorScheme.primary
    val display = remember(visible, cursorAlpha, primary) {
        buildAnnotatedString {
            append(visible)
            withStyle(SpanStyle(color = primary.copy(alpha = cursorAlpha))) {
                append("▍")
            }
        }
    }
    Text(
        text = display,
        modifier = modifier.testTag("assistant_stream_text"),
        style = MaterialTheme.typography.bodyLarge.copy(
            fontSize = 15.sp,
            lineHeight = 26.sp,
            color = MaterialTheme.colorScheme.onSurface,
        ),
    )
}

@Composable
internal fun DirectorActivityIndicator(phase: DirectorPhase) {
    Row(
        modifier = Modifier
            .heightIn(min = 20.dp)
            .testTag("assistant_activity")
            .semantics { liveRegion = LiveRegionMode.Polite },
        verticalAlignment = Alignment.CenterVertically,
    ) {
        CircularProgressIndicator(
            modifier = Modifier
                .size(13.dp)
                .testTag("assistant_activity_animation"),
            strokeWidth = 1.7.dp,
            color = MaterialTheme.colorScheme.primary,
        )
        Spacer(Modifier.width(6.dp))
        Text(
            text = stringResource(directorPhaseLabel(phase)),
            style = MaterialTheme.typography.labelMedium,
            fontSize = 12.sp,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.testTag("assistant_activity_status"),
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
internal fun ErrorMessage(text: String, spec: GlassSpec, hazeState: HazeState?) {
    GlassCard(
        hazeState = hazeState,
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
            modifier = Modifier.padding(horizontal = 13.dp, vertical = 10.dp),
        )
    }
}
