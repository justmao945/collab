package app.collab.ui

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
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import app.collab.ProviderUsageState
import app.collab.R
import app.collab.provider.ProviderCatalog
import app.collab.provider.ProviderSpec
import app.collab.provider.ProviderUsageFormat
import app.collab.provider.ProviderUsageParser
import kotlin.math.roundToInt

/**
 * Provider account usage/limits loaded through the injected Director gateway with the saved
 * credential. The raw key stays in the existing provider-route key editor and is never logged,
 * displayed here, or fetched directly by the UI.
 */
@Composable
internal fun ProviderUsageCard(
    provider: ProviderSpec,
    state: ProviderUsageState,
    onRefresh: () -> Unit,
) {
    val titleRes = if (provider.id == ProviderCatalog.KIMI_CODE) {
        R.string.provider_plan_usage_title
    } else {
        R.string.provider_usage_title
    }
    val emptyRes = if (provider.id == ProviderCatalog.KIMI_CODE) {
        R.string.provider_plan_usage_empty
    } else {
        R.string.provider_usage_empty
    }
    val hintRes = if (provider.id == ProviderCatalog.KIMI_CODE) {
        R.string.provider_plan_usage_hint
    } else {
        R.string.provider_usage_hint
    }
    SectionTitle(stringResource(titleRes))
    QuietCard(modifier = Modifier.testTag("provider_usage_${provider.id}")) {
        Column(
            modifier = Modifier.padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            when (val current = state) {
                ProviderUsageState.Loading -> {
                    Text(
                        text = stringResource(R.string.provider_usage_loading),
                        style = MaterialTheme.typography.bodySmall,
                        fontSize = 12.5.sp,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                ProviderUsageState.NotConfigured -> {
                    Text(
                        text = stringResource(emptyRes),
                        style = MaterialTheme.typography.bodySmall,
                        fontSize = 12.5.sp,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                ProviderUsageState.Error -> {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        TextButton(
                            onClick = onRefresh,
                            modifier = Modifier.testTag("provider_usage_retry"),
                        ) {
                            Text(
                                text = stringResource(R.string.provider_usage_error_retry),
                                style = MaterialTheme.typography.bodySmall,
                                fontSize = 12.5.sp,
                                fontWeight = FontWeight.SemiBold,
                                color = MaterialTheme.colorScheme.error,
                            )
                        }
                    }
                }
                is ProviderUsageState.Ready -> {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.End,
                    ) {
                        IconButton(
                            onClick = onRefresh,
                            modifier = Modifier
                                .size(36.dp)
                                .testTag("provider_usage_refresh"),
                        ) {
                            Icon(
                                imageVector = Icons.Default.Refresh,
                                contentDescription = stringResource(R.string.provider_usage_refresh),
                                tint = MaterialTheme.colorScheme.onSurfaceVariant,
                                modifier = Modifier.size(19.dp),
                            )
                        }
                    }
                    if (current.usage.limits.isEmpty()) {
                        Text(
                            text = stringResource(R.string.provider_usage_no_limits),
                            style = MaterialTheme.typography.bodySmall,
                            fontSize = 12.5.sp,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.testTag("provider_usage_no_limits"),
                        )
                    } else {
                        Column(verticalArrangement = Arrangement.spacedBy(11.dp)) {
                            current.usage.limits.forEach { limit -> UsageLimitRow(limit) }
                        }
                    }
                }
            }
            Text(
                text = stringResource(hintRes),
                style = MaterialTheme.typography.labelSmall,
                fontSize = 11.sp,
                lineHeight = 16.sp,
                color = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.78f),
            )
        }
    }
}

@Composable
private fun UsageLimitRow(limit: app.collab.provider.ProviderUsageLimit) {
    val percent = limit.percent.coerceIn(0.0, 100.0).roundToInt()
    val limited = limit.rateLimited || percent >= 100
    val warning = !limited && percent >= 80
    val accent: Color = when {
        limited -> MaterialTheme.colorScheme.error
        warning -> MaterialTheme.colorScheme.tertiary
        else -> MaterialTheme.colorScheme.primary
    }
    val labelRes = when (limit.id) {
        ProviderUsageParser.ROLLING -> R.string.provider_usage_limit_rolling
        ProviderUsageParser.WEEKLY -> R.string.provider_usage_limit_weekly
        else -> R.string.provider_usage_limit_monthly
    }
    val statusText = when {
        limit.rateLimited -> stringResource(R.string.provider_usage_rate_limited)
        percent >= 100 -> stringResource(R.string.provider_usage_limit_reached)
        else -> ""
    }
    val resetText = limit.resetsAt?.takeIf { it.isNotBlank() }
        ?.let { stringResource(R.string.provider_usage_reset, ProviderUsageFormat.resetTime(it)) }
        ?: stringResource(R.string.provider_usage_reset_unavailable)
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .testTag("provider_usage_${limit.id}"),
        verticalArrangement = Arrangement.spacedBy(5.dp),
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Text(
                text = stringResource(labelRes),
                style = MaterialTheme.typography.bodyMedium,
                fontSize = 13.sp,
                fontWeight = FontWeight.SemiBold,
                color = MaterialTheme.colorScheme.onSurface,
                modifier = Modifier.weight(1f),
            )
            Text(
                text = "$percent%",
                style = MaterialTheme.typography.bodyMedium,
                fontSize = 13.sp,
                fontWeight = FontWeight.SemiBold,
                color = if (limited || warning) accent else MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .height(6.dp)
                .clip(RoundedCornerShape(999.dp))
                .background(MaterialTheme.colorScheme.surfaceVariant),
        ) {
            if (percent > 0) {
                Box(
                    modifier = Modifier
                        .fillMaxWidth(percent / 100f)
                        .fillMaxHeight()
                        .clip(RoundedCornerShape(999.dp))
                        .background(accent),
                )
            }
        }
        Text(
            text = if (statusText.isNotEmpty()) "$statusText · $resetText" else resetText,
            style = MaterialTheme.typography.labelSmall,
            fontSize = 11.sp,
            lineHeight = 16.sp,
            color = if (limited) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
}
