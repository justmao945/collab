package app.collab.ui

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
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
import app.collab.provider.ProviderSpec

/**
 * Shared model/provider summary card for Chat and read-only child-agent detail.
 * Chat passes an [onClick] route; child detail omits it so the card never advertises model
 * navigation it cannot perform.
 */
@Composable
internal fun AgentModelSummaryCard(
    provider: ProviderSpec,
    providerLabel: String,
    modelName: String,
    contextWindowTokens: Long?,
    statusText: String,
    statusHighlighted: Boolean,
    contentTag: String,
    modifier: Modifier = Modifier,
    statusTag: String? = null,
    onClick: (() -> Unit)? = null,
) {
    QuietCard(modifier = modifier) {
        Column {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .then(
                        if (onClick != null) {
                            Modifier.clickable(role = Role.Button, onClick = onClick)
                        } else {
                            Modifier
                        },
                    )
                    .testTag(contentTag)
                    .padding(start = 14.dp, end = 12.dp, top = 13.dp, bottom = 13.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(11.dp),
            ) {
                ProviderMark(provider = provider, size = 44.dp)
                Column(
                    modifier = Modifier.weight(1f),
                    verticalArrangement = Arrangement.spacedBy(3.dp),
                ) {
                    Text(
                        text = modelName,
                        style = MaterialTheme.typography.titleSmall,
                        fontSize = 14.5.sp,
                        fontWeight = FontWeight.SemiBold,
                        color = MaterialTheme.colorScheme.onSurface,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    val contextText = contextWindowTokens
                        ?.takeIf { it > 0L }
                        ?.let {
                            stringResource(
                                R.string.agent_context_window,
                                contextWindowText(it),
                            )
                        }
                    val subtitle = listOfNotNull(
                        providerLabel.takeIf { it.isNotBlank() },
                        contextText,
                    ).joinToString(" · ").ifBlank { stringResource(R.string.worker_none) }
                    Text(
                        text = subtitle,
                        style = MaterialTheme.typography.bodySmall,
                        fontSize = 11.5.sp,
                        lineHeight = 16.sp,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
                CollabStatusPill(
                    text = statusText,
                    containerColor = if (statusHighlighted) {
                        MaterialTheme.colorScheme.primary.copy(alpha = 0.12f)
                    } else {
                        MaterialTheme.colorScheme.surfaceVariant
                    },
                    contentColor = if (statusHighlighted) {
                        MaterialTheme.colorScheme.primary
                    } else {
                        MaterialTheme.colorScheme.onSurfaceVariant
                    },
                    modifier = if (statusTag != null) Modifier.testTag(statusTag) else Modifier,
                )
                if (onClick != null) {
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
}
