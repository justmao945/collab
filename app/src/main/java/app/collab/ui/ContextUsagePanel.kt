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
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.ProgressBarRangeInfo
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.progressBarRangeInfo
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import app.collab.R
import app.collab.model.ContextUsage
import app.collab.model.ContextUsageDisplay
import app.collab.provider.ProviderCatalog
import app.collab.provider.ProviderQuota
import app.collab.provider.ProviderUsage

/** One 12 sp / 16 sp style for every line in the context breakdown sheet; hierarchy uses weight/colour. */
@Composable
internal fun contextDetailTextStyle() =
    MaterialTheme.typography.bodySmall.copy(fontSize = 12.sp, lineHeight = 16.sp)

/**
 * Compact context breakdown sheet shown above the composer: one header line with the provider
 * dot, model and effort pill; a full-width usage bar with one caption/percent line; and the
 * provider quota rows when the provider reported any quota.
 */
@Composable
internal fun ContextUsagePanel(
    lastPromptTokens: Long?,
    triggerTokens: Long,
    cachedPromptTokens: Long? = null,
    providerName: String,
    modelName: String,
    effort: String,
    modifier: Modifier = Modifier,
    providerUsage: ProviderUsage? = null,
    providerQuota: ProviderQuota? = null,
    nowEpochSeconds: Long = System.currentTimeMillis() / 1000L,
) {
    val title = stringResource(R.string.context_detail_title)
    val trigger = triggerTokens.coerceAtLeast(0L)
    val usedTokens = lastPromptTokens?.coerceAtLeast(0L)
    val usage = ContextUsage.display(usedTokens, trigger)
    val cacheHit = ContextUsage.cacheHit(cachedPromptTokens, usedTokens)
    Box(modifier = modifier.testTag("context_detail_panel")) {
        Surface(
            modifier = Modifier
                .fillMaxWidth()
                .testTag("context_detail_dialog")
                .semantics { contentDescription = title },
            shape = RoundedCornerShape(20.dp),
            color = MaterialTheme.colorScheme.surface,
            contentColor = MaterialTheme.colorScheme.onSurface,
            border = BorderStroke(1.dp, LocalCollabColors.current.cardBorder),
            tonalElevation = 0.dp,
            shadowElevation = 12.dp,
        ) {
            Column(
                modifier = Modifier.padding(horizontal = 16.dp, vertical = 14.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                ContextModelHeader(
                    providerName = providerName,
                    modelName = modelName,
                    effort = effort,
                )
                ContextUsageBlock(
                    usage = usage,
                    usedTokens = usedTokens ?: 0L,
                    triggerTokens = trigger,
                )
                if (cacheHit != null) {
                    Text(
                        text = stringResource(
                            R.string.context_detail_cache_hit,
                            cacheHit.percent,
                            ContextUsage.formatTokens(cacheHit.cachedTokens),
                            ContextUsage.formatTokens(cacheHit.totalTokens),
                        ),
                        modifier = Modifier.testTag("context_detail_cache_hit"),
                        style = contextDetailTextStyle(),
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
                ContextQuotaSection(
                    usage = providerUsage,
                    quota = providerQuota,
                    nowEpochSeconds = nowEpochSeconds,
                )
            }
        }
    }
}

@Composable
private fun ContextModelHeader(
    providerName: String,
    modelName: String,
    effort: String,
) {
    val dotColor = ProviderCatalog.providers.firstOrNull { it.name == providerName }
        ?.let { providerAccentColor(it.id) }
        ?: MaterialTheme.colorScheme.primary
    val effortText = effort.takeIf { it.isNotBlank() }?.let { effortLabel(it) }
        ?: stringResource(R.string.effort_default)
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .testTag("context_detail_header"),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Box(
            modifier = Modifier
                .size(10.dp)
                .clip(CircleShape)
                .background(dotColor),
        )
        Text(
            text = "$providerName · $modelName",
            modifier = Modifier
                .weight(1f)
                .testTag("context_detail_model"),
            style = contextDetailTextStyle(),
            fontWeight = FontWeight.SemiBold,
            color = MaterialTheme.colorScheme.onSurface,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
        Text(
            text = effortText,
            modifier = Modifier
                .testTag("context_detail_effort")
                .clip(RoundedCornerShape(999.dp))
                .background(MaterialTheme.colorScheme.surfaceVariant)
                .padding(horizontal = 6.dp, vertical = 3.dp),
            style = contextDetailTextStyle(),
            fontWeight = FontWeight.Medium,
            color = MaterialTheme.colorScheme.onSurface,
            maxLines = 1,
            softWrap = false,
        )
    }
}

@Composable
private fun ContextUsageBlock(
    usage: ContextUsageDisplay?,
    usedTokens: Long,
    triggerTokens: Long,
) {
    val fraction = ((usage?.percent ?: 0) / 100f).coerceIn(0f, 1f)
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .testTag("context_detail_usage"),
        verticalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .then(if (usage == null) Modifier.testTag("context_detail_empty") else Modifier),
            verticalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            ContextUsageBar(fraction = fraction)
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Text(
                    text = if (usage != null) {
                        stringResource(
                            R.string.context_detail_usage_caption,
                            ContextUsage.formatTokens(usedTokens),
                            ContextUsage.formatTokens(triggerTokens),
                        )
                    } else {
                        stringResource(R.string.context_detail_empty_hint)
                    },
                    modifier = Modifier
                        .weight(1f)
                        .testTag("context_detail_usage_caption"),
                    style = contextDetailTextStyle(),
                    color = MaterialTheme.colorScheme.onSurface,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                Text(
                    text = if (usage != null) {
                        stringResource(R.string.context_detail_percent_value, usage.percent)
                    } else {
                        "—"
                    },
                    modifier = Modifier.testTag("context_detail_percent"),
                    style = contextDetailTextStyle(),
                    fontWeight = FontWeight.SemiBold,
                    color = MaterialTheme.colorScheme.onSurface,
                    maxLines = 1,
                    softWrap = false,
                )
            }
        }
    }
}

@Composable
private fun ContextUsageBar(fraction: Float) {
    val clamped = fraction.coerceIn(0f, 1f)
    Box(
        modifier = Modifier
            .fillMaxWidth()
            .height(6.dp)
            .clip(RoundedCornerShape(999.dp))
            .background(MaterialTheme.colorScheme.surfaceVariant)
            .testTag("context_detail_usage_bar")
            .semantics { progressBarRangeInfo = ProgressBarRangeInfo(clamped, 0f..1f) },
    ) {
        if (clamped > 0f) {
            Box(
                modifier = Modifier
                    .fillMaxHeight()
                    .fillMaxWidth(clamped)
                    .clip(RoundedCornerShape(999.dp))
                    .background(MaterialTheme.colorScheme.primary)
                    .testTag("context_detail_usage_fill"),
            )
        }
    }
}
