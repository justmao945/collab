package app.collab.provider

import java.time.Instant
import java.time.OffsetDateTime

/**
 * Time-based pace helpers for utilization quota bars: where the clock says the bar should be,
 * and how long the remaining quota lasts at the current average burn rate.
 */
object QuotaPace {
    private const val FIVE_HOURS_SECONDS = 18_000L
    private const val WEEK_SECONDS = 604_800L
    /** Calendar months vary from 28 to 31 days; 30 days is the average used for pacing. */
    private const val MONTH_SECONDS = 2_592_000L

    fun windowDurationSeconds(id: String): Long? = when (id) {
        "5h", ProviderUsageParser.ROLLING -> FIVE_HOURS_SECONDS
        "7d", ProviderUsageParser.WEEKLY -> WEEK_SECONDS
        ProviderUsageParser.MONTHLY -> MONTH_SECONDS
        else -> null
    }

    /** ISO-8601 reset timestamp as epoch seconds, accepting offset or instant forms. */
    fun parseResetEpochSeconds(resetAtIso: String?): Long? {
        val raw = resetAtIso?.takeIf { it.isNotBlank() } ?: return null
        val instant = runCatching { OffsetDateTime.parse(raw).toInstant() }
            .recoverCatching { Instant.parse(raw) }
            .getOrNull()
            ?: return null
        return instant.epochSecond
    }

    fun expectedFraction(
        id: String,
        resetAtEpochSeconds: Long?,
        nowEpochSeconds: Long,
    ): Double? {
        val windowSeconds = windowDurationSeconds(id) ?: return null
        val resetAt = resetAtEpochSeconds ?: return null
        if (resetAt <= nowEpochSeconds) return null
        val remainingSeconds = resetAt - nowEpochSeconds
        return ((windowSeconds - remainingSeconds).toDouble() / windowSeconds).coerceIn(0.0, 1.0)
    }

    fun burnOutSeconds(
        usedPercent: Double,
        expectedFraction: Double,
        elapsedWindowSeconds: Long,
        remainingWindowSeconds: Long,
    ): Long? {
        if (usedPercent < 5.0 || usedPercent > 99.0) return null
        if (expectedFraction < 0.05 || expectedFraction > 0.98) return null
        val usedRatio = usedPercent / 100.0
        if (usedRatio <= expectedFraction) return null
        val elapsedSeconds = elapsedWindowSeconds.coerceAtLeast(1L)
        val secondsLeft = ((1.0 - usedRatio) / (usedRatio / elapsedSeconds)).toLong()
        return secondsLeft.takeIf { it in 1 until remainingWindowSeconds }
    }

    /** Same compact style as [ProviderQuotaFormat.remainingDuration]: `1h20m`, `45m`, `<1m`. */
    fun formatDuration(seconds: Long): String {
        if (seconds < 60L) return "<1m"
        val days = seconds / 86_400L
        if (days > 0L) {
            val hours = (seconds % 86_400L) / 3_600L
            return if (hours > 0L) "${days}d${hours}h" else "${days}d"
        }
        val hours = seconds / 3_600L
        val minutes = (seconds % 3_600L) / 60L
        return when {
            hours > 0L && minutes > 0L -> "${hours}h${minutes}m"
            hours > 0L -> "${hours}h"
            else -> "${minutes}m"
        }
    }
}
