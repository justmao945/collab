package app.collab.model

import kotlin.math.roundToInt

/** Pure context-usage ring state derived from real Director prompt tokens and the trigger. */
data class ContextUsageDisplay(
    val percent: Int,
    val usedTokens: Long,
    val limitTokens: Long,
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

    fun indeterminate(usedTokens: Long?, directorActive: Boolean): Boolean =
        usedTokens == null && directorActive
}
