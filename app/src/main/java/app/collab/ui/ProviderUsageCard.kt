package app.collab.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material3.CircularProgressIndicator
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
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import app.collab.ProviderUsageState
import app.collab.R
import app.collab.provider.ProviderCatalog
import app.collab.provider.ProviderQuotaFormat
import app.collab.provider.ProviderSpec
import app.collab.provider.ProviderUsageFormat
import app.collab.provider.ProviderUsageParser
import app.collab.provider.QuotaPace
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
    nowEpochSeconds: Long = System.currentTimeMillis() / 1000L,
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
    val statusText = providerUsageStatusText(
        state = state,
        emptyRes = emptyRes,
        nowEpochSeconds = nowEpochSeconds,
    )
    val refreshDescription = stringResource(R.string.provider_usage_refresh)
    val refreshEnabled = state is ProviderUsageState.Ready || state is ProviderUsageState.Error
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(start = 6.dp, end = 6.dp, top = 8.dp, bottom = 4.dp)
            .testTag("provider_usage_header"),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Column(
            modifier = Modifier.weight(1f),
            verticalArrangement = Arrangement.spacedBy(2.dp),
        ) {
            Text(
                text = stringResource(titleRes),
                style = MaterialTheme.typography.labelMedium,
                fontWeight = FontWeight.SemiBold,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            if (!statusText.isNullOrBlank()) {
                Text(
                    text = statusText,
                    style = MaterialTheme.typography.bodySmall,
                    fontSize = 11.5.sp,
                    lineHeight = 16.sp,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
        IconButton(
            onClick = onRefresh,
            enabled = refreshEnabled,
            modifier = Modifier
                .size(48.dp)
                .testTag("provider_usage_refresh")
                .semantics { contentDescription = refreshDescription },
        ) {
            if (state is ProviderUsageState.Loading) {
                CircularProgressIndicator(
                    modifier = Modifier.size(18.dp),
                    strokeWidth = 2.dp,
                    color = MaterialTheme.colorScheme.primary,
                )
            } else {
                Icon(
                    imageVector = Icons.Default.Refresh,
                    contentDescription = null,
                    tint = if (refreshEnabled) {
                        MaterialTheme.colorScheme.onSurfaceVariant
                    } else {
                        MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.38f)
                    },
                    modifier = Modifier.size(20.dp),
                )
            }
        }
    }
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
                is ProviderUsageState.Ready -> {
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
                            current.usage.limits.forEach { limit ->
                                UsageLimitRow(limit, nowEpochSeconds)
                            }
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
private fun providerUsageStatusText(
    state: ProviderUsageState,
    emptyRes: Int,
    nowEpochSeconds: Long,
): String? = when (val current = state) {
    ProviderUsageState.Loading -> stringResource(R.string.provider_usage_loading)
    ProviderUsageState.NotConfigured -> stringResource(emptyRes)
    ProviderUsageState.Error -> stringResource(R.string.provider_usage_error_status)
    is ProviderUsageState.Ready -> {
        val limits = current.usage.limits
        if (limits.isEmpty()) {
            null
        } else {
            val limited = limits.filter {
                ProviderUsageFormat.isLimited(it.rateLimited, it.percent)
            }
            if (limited.isNotEmpty()) {
                val status = if (limits.any { it.rateLimited }) {
                    stringResource(R.string.provider_usage_rate_limited)
                } else {
                    stringResource(R.string.provider_usage_limit_reached)
                }
                val countdown = limited.firstNotNullOfOrNull { limit ->
                    limit.resetsAt?.takeIf(String::isNotBlank)
                        ?.let { ProviderQuotaFormat.remainingDuration(it, nowEpochSeconds) }
                }
                if (countdown != null) {
                    stringResource(R.string.provider_usage_recovery, status, countdown)
                } else {
                    "$status · ${stringResource(R.string.provider_usage_reset_unavailable)}"
                }
            } else {
                val nextReset = limits.firstNotNullOfOrNull { it.resetsAt?.takeIf(String::isNotBlank) }
                nextReset?.let {
                    stringResource(R.string.provider_usage_reset, ProviderUsageFormat.resetTime(it))
                } ?: stringResource(R.string.provider_usage_reset_unavailable)
            }
        }
    }
}

@Composable
private fun UsageLimitRow(
    limit: app.collab.provider.ProviderUsageLimit,
    nowEpochSeconds: Long,
) {
    val labelStyle = MaterialTheme.typography.bodyMedium.copy(fontSize = 13.sp)
    val percent = limit.percent.coerceIn(0.0, 100.0).roundToInt()
    val limited = ProviderUsageFormat.isLimited(limit.rateLimited, limit.percent)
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
        limited -> stringResource(R.string.provider_usage_limit_reached)
        else -> ""
    }
    val resetText = limit.resetsAt?.takeIf { it.isNotBlank() }
        ?.let { stringResource(R.string.provider_usage_reset, ProviderUsageFormat.resetTime(it)) }
        ?: stringResource(R.string.provider_usage_reset_unavailable)
    val recoveryCountdown = if (limited) {
        limit.resetsAt?.takeIf { it.isNotBlank() }
            ?.let { ProviderQuotaFormat.remainingDuration(it, nowEpochSeconds) }
    } else {
        null
    }
    val footerText = if (limited && recoveryCountdown != null) {
        stringResource(R.string.provider_usage_recovery, statusText, recoveryCountdown)
    } else if (statusText.isNotEmpty()) {
        "$statusText · $resetText"
    } else {
        resetText
    }
    val resetEpoch = QuotaPace.parseResetEpochSeconds(limit.resetsAt)
    val expectedFraction = QuotaPace.expectedFraction(limit.id, resetEpoch, nowEpochSeconds)
    val expectedPercent = expectedFraction?.let { (it * 100).roundToInt().coerceIn(0, 100) }
    val windowSeconds = QuotaPace.windowDurationSeconds(limit.id)
    val remainingWindowSeconds = resetEpoch?.let { (it - nowEpochSeconds).coerceAtLeast(0L) }
    val burnOutSeconds = if (
        expectedFraction != null && windowSeconds != null && remainingWindowSeconds != null
    ) {
        val elapsed = (windowSeconds - remainingWindowSeconds).coerceIn(0L, windowSeconds)
        QuotaPace.burnOutSeconds(
            usedPercent = limit.percent.coerceIn(0.0, 100.0),
            expectedFraction = expectedFraction,
            elapsedWindowSeconds = elapsed,
            remainingWindowSeconds = remainingWindowSeconds,
        )
    } else {
        null
    }
    val footerDisplay = if (burnOutSeconds != null) {
        "$footerText · " + stringResource(
            R.string.quota_pace_burn_out,
            QuotaPace.formatDuration(burnOutSeconds),
        )
    } else {
        footerText
    }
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
            Row(
                modifier = Modifier.weight(1f),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Text(
                    text = stringResource(labelRes),
                    style = labelStyle,
                    fontWeight = FontWeight.SemiBold,
                    color = MaterialTheme.colorScheme.onSurface,
                )
                if (expectedPercent != null) {
                    Text(
                        text = stringResource(R.string.quota_pace_expected, expectedPercent),
                        modifier = Modifier.testTag("provider_usage_expected_${limit.id}"),
                        style = labelStyle.copy(fontSize = 11.sp, lineHeight = labelStyle.lineHeight),
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 1,
                    )
                }
            }
            Text(
                text = "$percent%",
                style = labelStyle,
                fontWeight = FontWeight.SemiBold,
                color = if (limited || warning) accent else MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        BoxWithConstraints(
            modifier = Modifier
                .fillMaxWidth()
                .height(12.dp),
        ) {
            Box(
                modifier = Modifier
                    .align(Alignment.Center)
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
            if (expectedFraction != null) {
                val tickOffset = (maxWidth * expectedFraction.toFloat() - 1.dp)
                    .coerceIn(0.dp, (maxWidth - 2.dp).coerceAtLeast(0.dp))
                Box(
                    modifier = Modifier
                        .align(Alignment.CenterStart)
                        .offset(x = tickOffset)
                        .width(2.dp)
                        .height(10.dp)
                        .background(MaterialTheme.colorScheme.onSurface)
                        .testTag("provider_usage_expected_tick_${limit.id}"),
                )
            }
        }
        Text(
            text = footerDisplay,
            style = MaterialTheme.typography.labelSmall,
            fontSize = 11.sp,
            lineHeight = 16.sp,
            color = if (limited) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
}
