package app.collab.provider

import java.time.Instant
import java.time.OffsetDateTime

/** Time-based pace helpers: expected window position for the marker on utilization quota bars. */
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

}
