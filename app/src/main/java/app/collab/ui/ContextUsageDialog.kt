package app.collab.ui

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Close
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import app.collab.R
import app.collab.model.ContextUsage
import java.text.NumberFormat

/**
 * Read-only context details for the current Director session. Usage is only the last provider
 * prompt-usage report; no cumulative, cache, speed or cost data is synthesized.
 */
@Composable
internal fun ContextUsageDialog(
    modelName: String,
    lastPromptTokens: Long?,
    contextWindowTokens: Long,
    thresholdPercent: Int,
    triggerTokens: Long,
    onDismiss: () -> Unit,
) {
    val tokenFormatter = remember { NumberFormat.getIntegerInstance() }
    val usedTokens = lastPromptTokens?.coerceAtLeast(0L)
    val usage = ContextUsage.display(lastPromptTokens, triggerTokens)
    val unknownValue = stringResource(R.string.context_detail_unknown_value)
    val usedTokensText = usedTokens?.let {
        stringResource(R.string.context_detail_tokens_value, tokenFormatter.format(it))
    } ?: stringResource(R.string.context_detail_not_reported)
    val windowTokensText = stringResource(
        R.string.context_detail_tokens_value,
        tokenFormatter.format(contextWindowTokens.coerceAtLeast(0L)),
    )
    val usedPercentText = usage?.let {
        stringResource(R.string.context_detail_percent_value, it.percent)
    } ?: unknownValue
    val remainingTokens = usedTokens?.let { (triggerTokens - it).coerceAtLeast(0L) }
    val remainingText = remainingTokens?.let {
        stringResource(R.string.context_detail_tokens_value, tokenFormatter.format(it))
    } ?: unknownValue
    val triggerTokensText = stringResource(
        R.string.context_detail_tokens_value,
        tokenFormatter.format(triggerTokens.coerceAtLeast(0L)),
    )

    Dialog(onDismissRequest = onDismiss) {
        Surface(
            modifier = Modifier
                .fillMaxWidth()
                .widthIn(max = 380.dp)
                .testTag("context_detail_dialog"),
            shape = RoundedCornerShape(26.dp),
            color = MaterialTheme.colorScheme.surface,
            contentColor = MaterialTheme.colorScheme.onSurface,
            border = BorderStroke(1.dp, LocalCollabColors.current.cardBorder),
            tonalElevation = 0.dp,
            shadowElevation = 12.dp,
        ) {
            Column(
                modifier = Modifier.padding(start = 18.dp, end = 18.dp, top = 16.dp, bottom = 16.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.Top,
                ) {
                    Column(
                        modifier = Modifier
                            .weight(1f)
                            .padding(top = 2.dp),
                        verticalArrangement = Arrangement.spacedBy(3.dp),
                    ) {
                        Text(
                            text = stringResource(R.string.context_detail_title),
                            style = MaterialTheme.typography.titleLarge,
                            fontSize = 18.sp,
                            fontWeight = FontWeight.SemiBold,
                            color = MaterialTheme.colorScheme.onSurface,
                        )
                        Text(
                            text = modelName,
                            style = MaterialTheme.typography.bodySmall,
                            fontSize = 12.sp,
                            lineHeight = 16.sp,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.testTag("context_detail_model"),
                        )
                    }
                    IconButton(
                        onClick = onDismiss,
                        modifier = Modifier.testTag("context_detail_close"),
                    ) {
                        Icon(
                            imageVector = Icons.Default.Close,
                            contentDescription = stringResource(R.string.context_detail_close),
                            tint = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                }

                QuietCard {
                    Column(
                        modifier = Modifier.padding(horizontal = 14.dp, vertical = 12.dp),
                        verticalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        Text(
                            text = stringResource(R.string.context_detail_usage_section),
                            style = MaterialTheme.typography.labelMedium,
                            fontSize = 12.sp,
                            fontWeight = FontWeight.SemiBold,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                        ContextDetailRow(
                            label = stringResource(R.string.context_detail_last_reported),
                            value = usedTokensText,
                            valueTag = "context_detail_used_tokens",
                        )
                        ContextDetailRow(
                            label = stringResource(R.string.context_detail_context_window),
                            value = windowTokensText,
                            valueTag = "context_detail_window",
                        )
                        ContextDetailRow(
                            label = stringResource(R.string.context_detail_used),
                            value = usedPercentText,
                            valueTag = "context_detail_used_percent",
                        )
                        ContextDetailRow(
                            label = stringResource(R.string.context_detail_remaining),
                            value = remainingText,
                            valueTag = "context_detail_remaining",
                        )
                    }
                }

                QuietCard {
                    Column(
                        modifier = Modifier.padding(horizontal = 14.dp, vertical = 12.dp),
                        verticalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        Text(
                            text = stringResource(R.string.context_detail_threshold_section),
                            style = MaterialTheme.typography.labelMedium,
                            fontSize = 12.sp,
                            fontWeight = FontWeight.SemiBold,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                        ContextDetailRow(
                            label = stringResource(R.string.agent_threshold_title),
                            value = stringResource(R.string.context_detail_percent_value, thresholdPercent),
                            valueTag = "context_detail_threshold_percent",
                        )
                        ContextDetailRow(
                            label = stringResource(R.string.context_detail_trigger_tokens),
                            value = triggerTokensText,
                            valueTag = "context_detail_trigger_tokens",
                        )
                    }
                }

                Text(
                    text = stringResource(R.string.context_detail_note),
                    style = MaterialTheme.typography.bodySmall,
                    fontSize = 11.5.sp,
                    lineHeight = 16.sp,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
    }
}

@Composable
private fun ContextDetailRow(
    label: String,
    value: String,
    valueTag: String,
) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.SpaceBetween,
    ) {
        Text(
            text = label,
            style = MaterialTheme.typography.bodySmall,
            fontSize = 12.5.sp,
            lineHeight = 17.sp,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.weight(1f),
        )
        Text(
            text = value,
            style = MaterialTheme.typography.bodySmall,
            fontSize = 12.5.sp,
            lineHeight = 17.sp,
            fontWeight = FontWeight.SemiBold,
            color = MaterialTheme.colorScheme.onSurface,
            modifier = Modifier
                .padding(start = 12.dp)
                .testTag(valueTag),
        )
    }
}
