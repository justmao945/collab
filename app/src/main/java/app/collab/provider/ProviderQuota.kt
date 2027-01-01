package app.collab.provider

import java.time.Instant
import java.time.OffsetDateTime
import java.time.ZonedDateTime
import java.time.format.DateTimeFormatter
import java.util.Locale
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update

/** One quota meter from provider headers or the authenticated usage endpoint. */
data class ProviderQuotaWindow(
    val id: String,
    /** Utilization windows report `percent` (0..100); counter windows report remaining/limit. */
    val utilization: Boolean,
    val limit: Long? = null,
    val remaining: Long? = null,
    val percent: Double? = null,
    val resetAtEpochSeconds: Long? = null,
    val resetAtIso: String? = null,
    val rateLimited: Boolean = false,
)

/** Latest provider quota snapshot; empty when the provider never sent quota headers. */
data class ProviderQuota(val windows: List<ProviderQuotaWindow> = emptyList()) {
    val isEmpty: Boolean get() = windows.isEmpty()

    companion object {
        private val USAGE_WINDOW_ORDER = listOf("rolling", "weekly", "monthly")

        /**
         * Merges the usage-endpoint windows with header-captured windows. Usage rows are fixed
         * order rolling -> weekly -> monthly (then any extra ids) and win over matching header
         * windows (`rolling`/`5h`, `weekly`/`7d`); remaining header-only windows (requests/tokens
         * and unmatched unified windows) follow in their captured order.
         */
        fun merge(usage: ProviderUsage?, headerQuota: ProviderQuota?): ProviderQuota {
            val usageLimits = usage?.limits.orEmpty()
                .distinctBy { it.id }
                .sortedBy { limit ->
                    USAGE_WINDOW_ORDER.indexOf(limit.id).let { if (it < 0) Int.MAX_VALUE else it }
                }
            val usageWindows = usageLimits.map { limit ->
                ProviderQuotaWindow(
                    id = limit.id,
                    utilization = true,
                    percent = limit.percent,
                    resetAtIso = limit.resetsAt?.takeIf { it.isNotBlank() },
                    rateLimited = limit.rateLimited,
                )
            }
            val usageIds = usageWindows.map { it.id }.toSet()
            val headerWindows = headerQuota?.windows.orEmpty().filterNot { window ->
                headerConflictsWithUsage(window.id, usageIds)
            }
            return ProviderQuota(usageWindows + headerWindows)
        }

        private fun headerConflictsWithUsage(headerId: String, usageIds: Set<String>): Boolean =
            when (headerId) {
                "5h" -> "rolling" in usageIds
                "7d" -> "weekly" in usageIds
                else -> headerId in usageIds
            }
        private const val MILLIS_THRESHOLD = 100_000_000_000L
        private val COUNTER_BUCKETS = listOf("requests", "tokens")
        private val UNIFIED_BUCKETS = listOf("5h", "7d")

        /**
         * Pure parser for common provider quota headers. Header names are matched
         * case-insensitively with `_` and `-` treated alike; malformed numbers are ignored and
         * unknown headers produce an empty quota instead of guessed values.
         */
        fun parse(providerId: String, headers: Map<String, String>): ProviderQuota {
            val normalized = HashMap<String, String>()
            for ((rawName, rawValue) in headers) {
                val name = rawName.trim().lowercase(Locale.ROOT).replace('_', '-')
                if (name.isNotEmpty() && !normalized.containsKey(name)) {
                    normalized[name] = rawValue.trim()
                }
            }
            val windows = ArrayList<ProviderQuotaWindow>()
            parseCounterFamily(normalized, "x-ratelimit", suffixFirst = true, windows)
            parseCounterFamily(normalized, "anthropic-ratelimit", suffixFirst = false, windows)
            parseUnsuffixedFamily(normalized, windows)
            parseUnifiedFamily(normalized, windows)
            val merged = LinkedHashMap<String, ProviderQuotaWindow>()
            for (window in windows) {
                val existing = merged[window.id]
                merged[window.id] = if (existing == null) {
                    window
                } else {
                    existing.copy(
                        limit = existing.limit ?: window.limit,
                        remaining = existing.remaining ?: window.remaining,
                        percent = existing.percent ?: window.percent,
                        resetAtEpochSeconds =
                            existing.resetAtEpochSeconds ?: window.resetAtEpochSeconds,
                    )
                }
            }
            return ProviderQuota(merged.values.toList())
        }

        private fun parseCounterFamily(
            headers: Map<String, String>,
            prefix: String,
            suffixFirst: Boolean,
            windows: MutableList<ProviderQuotaWindow>,
        ) {
            for (bucket in COUNTER_BUCKETS) {
                val limitKey = if (suffixFirst) "$prefix-limit-$bucket" else "$prefix-$bucket-limit"
                val remainingKey =
                    if (suffixFirst) "$prefix-remaining-$bucket" else "$prefix-$bucket-remaining"
                val resetKey = if (suffixFirst) "$prefix-reset-$bucket" else "$prefix-$bucket-reset"
                val limit = headers[limitKey]?.let(::parseNonNegativeLong)
                val remaining = headers[remainingKey]?.let(::parseNonNegativeLong)
                val reset = headers[resetKey]?.let(::parseResetEpoch)
                if (limit != null || remaining != null || reset != null) {
                    windows += ProviderQuotaWindow(
                        id = bucket,
                        utilization = false,
                        limit = limit,
                        remaining = remaining,
                        resetAtEpochSeconds = reset,
                    )
                }
            }
        }

        private fun parseUnsuffixedFamily(
            headers: Map<String, String>,
            windows: MutableList<ProviderQuotaWindow>,
        ) {
            val limit = headers["x-ratelimit-limit"]?.let(::parseNonNegativeLong)
            val remaining = headers["x-ratelimit-remaining"]?.let(::parseNonNegativeLong)
            val reset = headers["x-ratelimit-reset"]?.let(::parseResetEpoch)
            if (limit != null || remaining != null || reset != null) {
                windows += ProviderQuotaWindow(
                    id = "requests",
                    utilization = false,
                    limit = limit,
                    remaining = remaining,
                    resetAtEpochSeconds = reset,
                )
            }
        }

        private fun parseUnifiedFamily(
            headers: Map<String, String>,
            windows: MutableList<ProviderQuotaWindow>,
        ) {
            val fallbackReset =
                headers["anthropic-ratelimit-unified-reset"]?.let(::parseResetEpoch)
            for (bucket in UNIFIED_BUCKETS) {
                val percent = headers["anthropic-ratelimit-unified-$bucket-utilization"]
                    ?.let(::parseUtilizationPercent)
                val reset = headers["anthropic-ratelimit-unified-$bucket-reset"]
                    ?.let(::parseResetEpoch) ?: fallbackReset
                if (percent != null || reset != null) {
                    windows += ProviderQuotaWindow(
                        id = bucket,
                        utilization = true,
                        percent = percent,
                        resetAtEpochSeconds = reset,
                    )
                }
            }
        }

        private fun parseNonNegativeLong(raw: String): Long? =
            raw.trim().toLongOrNull()?.takeIf { it >= 0L }

        private fun parseUtilizationPercent(raw: String): Double? {
            val value = raw.trim().toDoubleOrNull() ?: return null
            if (!value.isFinite() || value < 0.0) return null
            return when {
                value <= 1.0 -> value * 100.0
                value <= 100.0 -> value
                else -> null
            }
        }

        private fun parseResetEpoch(raw: String): Long? {
            val value = raw.trim()
            if (value.isEmpty()) return null
            val numeric = value.toLongOrNull()
            if (numeric != null) {
                if (numeric <= 0L) return null
                return if (numeric >= MILLIS_THRESHOLD) numeric / 1000L else numeric
            }
            val instant = runCatching { Instant.parse(value) }.getOrNull()
                ?: runCatching { OffsetDateTime.parse(value).toInstant() }.getOrNull()
                ?: runCatching {
                    ZonedDateTime.parse(value, DateTimeFormatter.RFC_1123_DATE_TIME).toInstant()
                }.getOrNull()
                ?: return null
            return instant.epochSecond.takeIf { it > 0L }
        }
    }
}

/** Compact reset countdown plus whether the window is recovering from a limit. */
data class QuotaResetDisplay(val countdown: String, val recovery: Boolean)

object ProviderQuotaFormat {
    /**
     * Compact countdown for a quota window's reset time, preferring ISO over epoch. Returns null
     * when no usable reset time remains; [QuotaResetDisplay.recovery] is true when the window is
     * rate-limited or at/over 100%.
     */
    fun resetDisplay(
        rateLimited: Boolean,
        percent: Double?,
        resetAtIso: String?,
        resetAtEpochSeconds: Long?,
        nowEpochSeconds: Long,
    ): QuotaResetDisplay? {
        val countdown = resetAtIso?.takeIf { it.isNotBlank() }
            ?.let { remainingDuration(it, nowEpochSeconds) }
            ?: resetAtEpochSeconds?.let { remainingDuration(it, nowEpochSeconds) }
            ?: return null
        return QuotaResetDisplay(
            countdown = countdown,
            recovery = ProviderUsageFormat.isLimited(rateLimited, percent),
        )
    }

    /**
     * Remaining time until [resetAtEpochSeconds] at [nowEpochSeconds] as a compact countdown:
     * `HhMm` under a day (`2h15m`, `5h`, `30m`, `<1m`), `DdHh` from a day on (`23d4h`, `2d`),
     * omitting zero units. Returns null once the reset has passed.
     */
    fun remainingDuration(resetAtEpochSeconds: Long, nowEpochSeconds: Long): String? {
        val seconds = resetAtEpochSeconds - nowEpochSeconds
        if (seconds <= 0L) return null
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

    /** Same countdown for an ISO-8601 reset timestamp; unparseable input yields null. */
    fun remainingDuration(resetAtIso: String, nowEpochSeconds: Long): String? {
        val instant = runCatching { OffsetDateTime.parse(resetAtIso).toInstant() }
            .recoverCatching { Instant.parse(resetAtIso) }
            .getOrNull()
            ?: return null
        return remainingDuration(instant.epochSecond, nowEpochSeconds)
    }
}

/** Memory-only latest quota per provider; never persisted, cleared with the app session. */
class ProviderQuotaStore {
    private val _quotas = MutableStateFlow<Map<String, ProviderQuota>>(emptyMap())
    val quotas: StateFlow<Map<String, ProviderQuota>> = _quotas.asStateFlow()

    fun update(providerId: String, quota: ProviderQuota) {
        val id = providerId.trim()
        if (id.isEmpty() || quota.isEmpty) return
        _quotas.update { it + (id to quota) }
    }

    fun clear() {
        _quotas.value = emptyMap()
    }
}
