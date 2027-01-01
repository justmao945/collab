package app.collab.model

import java.util.Locale
import kotlin.math.roundToInt

/** Pure context-usage ring state derived from real Director prompt tokens and the trigger. */
data class ContextUsageDisplay(
    val percent: Int,
    val usedTokens: Long,
    val limitTokens: Long,
)

/** Prompt-cache hit display derived from real provider cached/total prompt tokens. */
data class ContextCacheDisplay(
    val percent: Int,
    val cachedTokens: Long,
    val totalTokens: Long,
)

object ContextUsage {
    fun display(usedTokens: Long?, triggerTokens: Long): ContextUsageDisplay? {
        if (usedTokens == null || triggerTokens <= 0L) return null
        val used = usedTokens.coerceAtLeast(0L)
        val percent = ((used.toDouble() / triggerTokens.toDouble()) * 100.0)
            .roundToInt()
            .coerceIn(0, 100)
        return ContextUsageDisplay(percent = percent, usedTokens = used, limitTokens = triggerTokens)
    }

    fun showRing(usedTokens: Long?, directorActive: Boolean): Boolean =
        usedTokens != null || directorActive

    /**
     * Cache hit share of the prompt tokens. Hidden (null) when either value is missing or the
     * total is zero; cached tokens above the total clamp to 100%.
     */
    fun cacheHit(cachedTokens: Long?, totalTokens: Long?): ContextCacheDisplay? {
        if (cachedTokens == null || totalTokens == null) return null
        if (cachedTokens < 0L || totalTokens <= 0L) return null
        val cached = cachedTokens.coerceAtMost(totalTokens)
        val percent = ((cached.toDouble() / totalTokens.toDouble()) * 100.0)
            .roundToInt()
            .coerceIn(0, 100)
        return ContextCacheDisplay(
            percent = percent,
            cachedTokens = cached,
            totalTokens = totalTokens,
        )
    }

    fun indeterminate(usedTokens: Long?, directorActive: Boolean): Boolean =
        usedTokens == null && directorActive

    /** Compact token labels following Craft's k/M formatting (for example 262k, 1M). */
    fun formatTokens(value: Long): String {
        val tokens = value.coerceAtLeast(0L)
        fun fixed(scaled: Double, digits: Int): String =
            String.format(Locale.ROOT, "%.${digits}f", scaled).removeSuffix(".0")
        return when {
            tokens >= 1_000_000L -> {
                val digits = if (tokens >= 10_000_000L) 0 else 1
                fixed(tokens / 1_000_000.0, digits) + "M"
            }
            tokens >= 1_000L -> {
                val digits = if (tokens >= 100_000L) 0 else 1
                fixed(tokens / 1_000.0, digits) + "k"
            }
            else -> tokens.toString()
        }
    }
}
