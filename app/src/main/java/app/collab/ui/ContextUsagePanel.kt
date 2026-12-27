package app.collab.ui

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.ProgressBarRangeInfo
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.progressBarRangeInfo
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import app.collab.R
import app.collab.model.ContextUsage

/**
 * Craft-style context breakdown sheet shown above the composer. The compact meta row and usage
 * bar use only the provider's last prompt-token report; missing usage stays an honest empty state.
 */
@Composable
internal fun ContextUsagePanel(
    lastPromptTokens: Long?,
    contextWindowTokens: Long,
    triggerTokens: Long,
    modifier: Modifier = Modifier,
) {
    val title = stringResource(R.string.context_detail_title)
    val usedTokens = lastPromptTokens?.coerceAtLeast(0L)
    val windowTokens = contextWindowTokens.coerceAtLeast(0L)
    val trigger = triggerTokens.coerceAtLeast(0L)
    Box(modifier = modifier.testTag("context_detail_panel")) {
        Surface(
            modifier = Modifier
                .fillMaxWidth()
                .testTag("context_detail_dialog")
                .semantics { contentDescription = title },
            shape = RoundedCornerShape(18.dp),
            color = MaterialTheme.colorScheme.surface,
            contentColor = MaterialTheme.colorScheme.onSurface,
            border = BorderStroke(1.dp, LocalCollabColors.current.cardBorder),
            tonalElevation = 0.dp,
            shadowElevation = 12.dp,
        ) {
            Column(
                modifier = Modifier.padding(12.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                if (usedTokens == null) {
                    EmptyContextUsage()
                } else {
                    ContextUsageContent(
                        usedTokens = usedTokens,
                        windowTokens = windowTokens,
                        triggerTokens = trigger,
                    )
                }
            }
        }
    }
}

@Composable
private fun EmptyContextUsage() {
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 4.dp, vertical = 10.dp)
            .testTag("context_detail_empty"),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        Text(
            text = stringResource(R.string.context_detail_empty_title),
            style = MaterialTheme.typography.bodySmall,
            fontSize = 12.5.sp,
            lineHeight = 17.sp,
            fontWeight = FontWeight.SemiBold,
            color = MaterialTheme.colorScheme.onSurface,
            textAlign = TextAlign.Center,
        )
        Text(
            text = stringResource(R.string.context_detail_empty_hint),
            style = MaterialTheme.typography.bodySmall,
            fontSize = 11.5.sp,
            lineHeight = 17.sp,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            textAlign = TextAlign.Center,
        )
    }
}

@Composable
private fun ContextUsageContent(
    usedTokens: Long,
    windowTokens: Long,
    triggerTokens: Long,
) {
    val percent = ContextUsage.display(usedTokens, triggerTokens)?.percent
    val thresholdText = ContextUsage.formatTokens(triggerTokens)
    val thresholdMeta = if (percent != null) {
        stringResource(R.string.context_detail_threshold_meta, thresholdText, percent)
    } else {
        stringResource(R.string.context_detail_threshold_only, thresholdText)
    }
    val remainingTokens = (triggerTokens - usedTokens).coerceAtLeast(0L)
    val remainingPercent = percent?.let { (100 - it).coerceIn(0, 100) }
    val fraction = (percent ?: 0) / 100f
    Row(
        modifier = Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        Text(
            text = stringResource(
                R.string.context_detail_used_over_window,
                ContextUsage.formatTokens(usedTokens),
                ContextUsage.formatTokens(windowTokens),
            ),
            modifier = Modifier
                .weight(1f)
                .testTag("context_detail_used_window"),
            style = MaterialTheme.typography.bodySmall,
            fontSize = 11.sp,
            lineHeight = 15.sp,
            fontWeight = FontWeight.Medium,
            color = MaterialTheme.colorScheme.onSurface,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
        Text(
            text = thresholdMeta,
            modifier = Modifier.testTag("context_detail_threshold"),
            style = MaterialTheme.typography.bodySmall,
            fontSize = 11.sp,
            lineHeight = 15.sp,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
    }
    Box(
        modifier = Modifier
            .fillMaxWidth()
            .height(8.dp)
            .clip(RoundedCornerShape(999.dp))
            .background(MaterialTheme.colorScheme.surfaceVariant)
            .testTag("context_detail_usage_bar")
            .semantics {
                progressBarRangeInfo = if (percent == null) {
                    ProgressBarRangeInfo.Indeterminate
                } else {
                    ProgressBarRangeInfo(fraction.coerceIn(0f, 1f), 0f..1f)
                }
            },
    ) {
        if (fraction > 0f) {
            Box(
                modifier = Modifier
                    .fillMaxHeight()
                    .fillMaxWidth(fraction.coerceIn(0f, 1f))
                    .clip(RoundedCornerShape(999.dp))
                    .background(MaterialTheme.colorScheme.primary),
            )
        }
    }
    Column(
        modifier = Modifier.testTag("context_detail_rows"),
        verticalArrangement = Arrangement.spacedBy(7.dp),
    ) {
        ContextUsageRow(
            dotColor = MaterialTheme.colorScheme.primary,
            label = stringResource(R.string.context_detail_used),
            tokens = ContextUsage.formatTokens(usedTokens),
            percent = percent,
            tokensTag = "context_detail_used_tokens",
            percentTag = "context_detail_used_percent",
        )
        ContextUsageRow(
            dotColor = MaterialTheme.colorScheme.outline,
            label = stringResource(R.string.context_detail_remaining),
            tokens = ContextUsage.formatTokens(remainingTokens),
            percent = remainingPercent,
            tokensTag = "context_detail_remaining",
            percentTag = "context_detail_remaining_percent",
        )
    }
    Text(
        text = stringResource(R.string.context_detail_note),
        modifier = Modifier
            .fillMaxWidth()
            .testTag("context_detail_note"),
        style = MaterialTheme.typography.bodySmall,
        fontSize = 10.5.sp,
        lineHeight = 15.sp,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
        textAlign = TextAlign.End,
    )
}

@Composable
private fun ContextUsageRow(
    dotColor: Color,
    label: String,
    tokens: String,
    percent: Int?,
    tokensTag: String,
    percentTag: String,
) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Box(
            modifier = Modifier
                .size(8.dp)
                .clip(CircleShape)
                .background(dotColor),
        )
        Text(
            text = label,
            modifier = Modifier.weight(1f),
            style = MaterialTheme.typography.bodySmall,
            fontSize = 12.sp,
            lineHeight = 16.sp,
            color = MaterialTheme.colorScheme.onSurface,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
        Text(
            text = tokens,
            modifier = Modifier.testTag(tokensTag),
            style = MaterialTheme.typography.bodySmall,
            fontSize = 11.sp,
            lineHeight = 16.sp,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        if (percent != null) {
            Text(
                text = stringResource(R.string.context_detail_percent_value, percent),
                modifier = Modifier
                    .widthIn(min = 44.dp)
                    .testTag(percentTag),
                style = MaterialTheme.typography.bodySmall,
                fontSize = 12.sp,
                lineHeight = 16.sp,
                fontWeight = FontWeight.SemiBold,
                color = MaterialTheme.colorScheme.onSurface,
                textAlign = TextAlign.End,
            )
        }
    }
}
