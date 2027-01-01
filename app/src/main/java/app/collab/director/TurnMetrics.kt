package app.collab.director

import app.collab.model.TokenUsage
import app.collab.provider.ModelCharge
import app.collab.provider.ReplyMetrics
import app.collab.provider.modelCost
import java.util.Locale

/**
 * Accumulates token usage, costs and elapsed time for one Director trigger (prompt or
 * worker_done) across every round so the final assistant row shows the full-turn metrics.
 */
class TurnMetricsAccumulator(private val turnStartedAt: Long) {
    private var promptTokens: Long = 0
    private var cachedTokens: Long = 0
    private var completionTokens: Long = 0
    private val costs = linkedMapOf<String, Double>()
    private var costUnavailable: Boolean = false

    fun recordUsage(
        usage: TokenUsage?,
        providerId: String,
        modelId: String,
        atMillis: Long,
    ) {
        if (usage == null) {
            costUnavailable = true
            return
        }
        val prompt = (usage.promptTokens ?: 0).coerceAtLeast(0)
        val cached = (usage.cachedPromptTokens ?: 0).coerceAtLeast(0)
        val completion = (usage.completionTokens ?: 0).coerceAtLeast(0)
        promptTokens += prompt.toLong()
        cachedTokens += cached.toLong()
        completionTokens += completion.toLong()
        val cost = modelCost(
            providerId = providerId,
            modelId = modelId,
            charge = ModelCharge(
                promptTokens = prompt,
                cacheHitTokens = cached,
                completionTokens = completion,
            ),
            atMillis = atMillis,
        )
        if (cost == null) {
            costUnavailable = true
            return
        }
        costs[cost.currency] = (costs[cost.currency] ?: 0.0) + cost.amount.coerceAtLeast(0.0)
    }

    fun snapshot(nowMillis: Long): ReplyMetrics = ReplyMetrics(
        durationMs = (nowMillis - turnStartedAt).coerceAtLeast(0L),
        promptTokens = promptTokens,
        cachedTokens = cachedTokens,
        completionTokens = completionTokens,
        costs = costs.toMap(),
        costUnavailable = costUnavailable,
    )
}

/** Craft-style reply duration: one decimal below 10 s, whole seconds from 10 s on. */
fun formatReplyDuration(durationMs: Long): String {
    val seconds = durationMs.coerceAtLeast(0L) / 1000.0
    return if (seconds < 10.0) {
        String.format(Locale.ROOT, "%.1f", Math.round(seconds * 10.0) / 10.0)
    } else {
        Math.round(seconds).toString()
    }
}
