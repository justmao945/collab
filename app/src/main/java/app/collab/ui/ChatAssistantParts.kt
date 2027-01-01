package app.collab.ui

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
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import app.collab.R
import app.collab.TimelineItem
import app.collab.director.DirectorPhase
import dev.chrisbanes.haze.HazeState

@Composable
internal fun DirectorActivityIndicator(
    phase: DirectorPhase,
    modifier: Modifier = Modifier,
) {
    Row(
        modifier = modifier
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
            modifier = Modifier.padding(horizontal = 16.dp, vertical = 12.dp),
        )
    }
}
