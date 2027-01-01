package app.collab.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.wrapContentWidth
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import app.collab.R
import app.collab.model.ContextUsage
import app.collab.provider.ProviderQuota
import app.collab.provider.ProviderQuotaFormat
import app.collab.provider.ProviderQuotaWindow
import app.collab.provider.QuotaPace
import app.collab.provider.ProviderUsage
import app.collab.provider.ProviderUsageFormat
import kotlin.math.roundToInt

/**
 * Provider quota block: usage-endpoint windows first, then header-only counters. The block is
 * omitted entirely when no window carries any quota data.
 */
@Composable
internal fun ContextQuotaSection(
    usage: ProviderUsage?,
    quota: ProviderQuota?,
    nowEpochSeconds: Long = System.currentTimeMillis() / 1000L,
) {
    val merged = remember(usage, quota) { ProviderQuota.merge(usage, quota) }
    val windows = merged.windows.filter(::hasQuotaContent)
    if (windows.isEmpty()) return
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .padding(top = 8.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        for (window in windows) {
            ContextQuotaRow(
                window = window,
                label = quotaWindowLabel(window.id),
                nowEpochSeconds = nowEpochSeconds,
            )
        }
    }
}

private fun hasQuotaContent(window: ProviderQuotaWindow): Boolean =
    window.percent != null ||
        window.limit != null ||
        window.remaining != null ||
        window.resetAtIso?.isNotBlank() == true ||
        window.resetAtEpochSeconds != null

@Composable
private fun quotaWindowLabel(id: String): String = when (id) {
    "requests" -> stringResource(R.string.context_detail_quota_requests)
    "tokens" -> stringResource(R.string.context_detail_quota_tokens)
    "5h", "rolling" -> stringResource(R.string.context_detail_quota_5h)
    "7d", "weekly" -> stringResource(R.string.context_detail_quota_weekly)
    "monthly" -> stringResource(R.string.context_detail_quota_monthly)
    else -> id
}

@Composable
private fun quotaWindowValue(window: ProviderQuotaWindow): String? {
    if (window.utilization) {
        val percent = window.percent?.roundToInt()?.coerceIn(0, 100) ?: return null
        return stringResource(R.string.context_detail_percent_value, percent)
    }
    val remaining = window.remaining
    val limit = window.limit
    return when {
        remaining != null && limit != null ->
            "${formatQuotaNumber(remaining, window.id)} / ${formatQuotaNumber(limit, window.id)}"
        remaining != null -> formatQuotaNumber(remaining, window.id)
        limit != null -> formatQuotaNumber(limit, window.id)
        else -> null
    }
}

private fun formatQuotaNumber(value: Long, windowId: String): String =
    if (windowId == "tokens") ContextUsage.formatTokens(value) else value.toString()

@Composable
private fun ContextQuotaRow(
    window: ProviderQuotaWindow,
    label: String,
    nowEpochSeconds: Long,
) {
    val rowStyle = contextDetailTextStyle()
    val limited = ProviderUsageFormat.isLimited(window.rateLimited, window.percent)
    val error = MaterialTheme.colorScheme.error
    val value = quotaWindowValue(window)
    val reset = ProviderQuotaFormat.resetDisplay(
        rateLimited = window.rateLimited,
        percent = window.percent,
        resetAtIso = window.resetAtIso,
        resetAtEpochSeconds = window.resetAtEpochSeconds,
        nowEpochSeconds = nowEpochSeconds,
    )
    val percent = if (window.utilization) {
        window.percent?.roundToInt()?.coerceIn(0, 100)
    } else {
        null
    }
    val resetEpoch = window.resetAtEpochSeconds
        ?: QuotaPace.parseResetEpochSeconds(window.resetAtIso)
    val expectedFraction = if (window.utilization && window.percent != null) {
        QuotaPace.expectedFraction(window.id, resetEpoch, nowEpochSeconds)
    } else {
        null
    }
    val expectedPercent = expectedFraction?.let { (it * 100).roundToInt().coerceIn(0, 100) }
    val windowSeconds = QuotaPace.windowDurationSeconds(window.id)
    val remainingWindowSeconds = resetEpoch?.let { (it - nowEpochSeconds).coerceAtLeast(0L) }
    val burnOutSeconds = if (
        expectedFraction != null && windowSeconds != null &&
        remainingWindowSeconds != null && window.percent != null
    ) {
        val elapsed = (windowSeconds - remainingWindowSeconds).coerceIn(0L, windowSeconds)
        QuotaPace.burnOutSeconds(
            usedPercent = window.percent.coerceIn(0.0, 100.0),
            expectedFraction = expectedFraction,
            elapsedWindowSeconds = elapsed,
            remainingWindowSeconds = remainingWindowSeconds,
        )
    } else {
        null
    }
    Column(
        modifier = Modifier.fillMaxWidth(),
        verticalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Row(
                modifier = Modifier.weight(1f),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    text = label,
                    modifier = Modifier
                        .weight(1f, fill = false)
                        .testTag("context_detail_quota_label_${window.id}"),
                    style = rowStyle,
                    color = MaterialTheme.colorScheme.onSurface,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                if (expectedPercent != null) {
                    Spacer(Modifier.width(8.dp))
                    Text(
                        text = stringResource(R.string.quota_pace_expected, expectedPercent),
                        modifier = Modifier.testTag("context_detail_quota_expected_${window.id}"),
                        style = rowStyle.copy(fontSize = 11.sp, lineHeight = rowStyle.lineHeight),
                        fontWeight = FontWeight.Normal,
                        color = MaterialTheme.colorScheme.onSurface,
                        maxLines = 1,
                    )
                }
                if (limited) {
                    Spacer(Modifier.width(4.dp))
                    Text(
                        text = stringResource(R.string.context_detail_quota_limited),
                        modifier = Modifier
                            .testTag("context_detail_quota_limited_${window.id}")
                            .clip(RoundedCornerShape(999.dp))
                            .background(error.copy(alpha = 0.12f))
                            .padding(horizontal = 4.dp, vertical = 1.dp),
                        style = MaterialTheme.typography.labelSmall,
                        color = error,
                        maxLines = 1,
                        softWrap = false,
                    )
                }
            }
            Row(
                modifier = Modifier.wrapContentWidth(),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                if (value != null) {
                    Text(
                        text = value,
                        modifier = Modifier.testTag("context_detail_quota_${window.id}"),
                        style = rowStyle,
                        fontWeight = FontWeight.Medium,
                        color = if (limited) error else MaterialTheme.colorScheme.onSurface,
                        maxLines = 1,
                        softWrap = false,
                    )
                }
                if (reset != null) {
                    Text(
                        text = stringResource(
                            if (reset.recovery) {
                                R.string.context_detail_quota_recovers_in
                            } else {
                                R.string.context_detail_quota_reset
                            },
                            reset.countdown,
                        ),
                        modifier = Modifier.testTag("context_detail_quota_reset_${window.id}"),
                        style = rowStyle,
                        color = if (limited) error else MaterialTheme.colorScheme.onSurface,
                        maxLines = 1,
                        softWrap = false,
                    )
                }
            }
        }
        if (percent != null) {
            val fraction = (percent / 100f).coerceIn(0f, 1f)
            BoxWithConstraints(
                modifier = Modifier
                    .fillMaxWidth()
                    .height(12.dp)
                    .testTag("context_detail_quota_bar_${window.id}"),
            ) {
                Box(
                    modifier = Modifier
                        .align(Alignment.Center)
                        .fillMaxWidth()
                        .height(4.dp)
                        .clip(RoundedCornerShape(999.dp))
                        .background(MaterialTheme.colorScheme.surfaceVariant),
                ) {
                    if (fraction > 0f) {
                        Box(
                            modifier = Modifier
                                .fillMaxHeight()
                                .fillMaxWidth(fraction)
                                .clip(RoundedCornerShape(999.dp))
                                .background(
                                    if (limited) error else MaterialTheme.colorScheme.primary,
                                )
                                .testTag("context_detail_quota_bar_fill_${window.id}"),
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
                            .testTag("context_detail_quota_expected_tick_${window.id}"),
                    )
                }
            }
        }
        if (burnOutSeconds != null) {
            Text(
                text = stringResource(
                    R.string.quota_pace_burn_out,
                    QuotaPace.formatDuration(burnOutSeconds),
                ),
                modifier = Modifier.testTag("context_detail_quota_burnout_${window.id}"),
                style = rowStyle.copy(fontSize = 11.sp, lineHeight = rowStyle.lineHeight),
                color = MaterialTheme.colorScheme.tertiary,
                maxLines = 1,
            )
        }
    }
}
