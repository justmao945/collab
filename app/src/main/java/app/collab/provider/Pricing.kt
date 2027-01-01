package app.collab.provider

import java.time.Instant
import java.time.ZoneOffset
import java.util.Locale
import kotlin.math.roundToInt
import kotlinx.serialization.Serializable

/** Token counts for one request; prompt tokens already include cache hits. */
data class ModelCharge(
    val promptTokens: Int,
    val cacheHitTokens: Int,
    val completionTokens: Int,
)

data class Money(val amount: Double, val currency: String)

data class ModelPricing(
    val currency: String,
    val cacheHit: Double,
    val cacheMiss: Double,
    val output: Double,
    val peakMultiplier: Double,
)

/** Footer metrics for one assistant reply; the final reply of a turn covers the whole turn. */
@Serializable
data class ReplyMetrics(
    val durationMs: Long,
    val promptTokens: Long,
    val cachedTokens: Long,
    val completionTokens: Long,
    val costs: Map<String, Double> = emptyMap(),
    val costUnavailable: Boolean = false,
)

const val CURRENCY_CNY = "CNY"
const val CURRENCY_USD = "USD"

private val CURRENCY_ORDER = listOf(CURRENCY_CNY, CURRENCY_USD)
private val BEIJING_OFFSET: ZoneOffset = ZoneOffset.ofHours(8)

private val MODEL_PRICING: Map<Pair<String, String>, ModelPricing> = mapOf(
    (ProviderCatalog.KIMI_CODE to ProviderCatalog.KIMI_MODEL) to ModelPricing(
        currency = CURRENCY_CNY,
        cacheHit = 1.3,
        cacheMiss = 13.0,
        output = 68.0,
        peakMultiplier = 1.0,
    ),
    (ProviderCatalog.KIMI_CODE to ProviderCatalog.KIMI_FLASH_MODEL) to ModelPricing(
        currency = CURRENCY_CNY,
        cacheHit = 0.04,
        cacheMiss = 2.0,
        output = 8.0,
        peakMultiplier = 1.0,
    ),
    (ProviderCatalog.OPENCODE_GO to ProviderCatalog.OPENCODE_GO_MODEL) to ModelPricing(
        currency = CURRENCY_USD,
        cacheHit = 0.003,
        cacheMiss = 0.15,
        output = 0.6,
        peakMultiplier = 2.0,
    ),
)

fun modelPricing(providerId: String, modelId: String): ModelPricing? =
    MODEL_PRICING[providerId to modelId]

/** True inside either provider's peak billing window: Beijing Mon-Fri 09:00-12:00 and 14:00-18:00. */
fun isPeakWindow(at: Instant): Boolean = isPeakWindow(at.toEpochMilli())

fun isPeakWindow(atMillis: Long): Boolean {
    val beijing = Instant.ofEpochMilli(atMillis).atOffset(BEIJING_OFFSET)
    val day = beijing.dayOfWeek.value // 1 = Monday ... 7 = Sunday
    if (day == 6 || day == 7) return false
    val minutes = beijing.hour * 60 + beijing.minute
    return (minutes >= 9 * 60 && minutes < 12 * 60) || (minutes >= 14 * 60 && minutes < 18 * 60)
}

/** Token cost for one request at the model's list prices; null when the model has no price. */
fun modelCost(providerId: String, modelId: String, charge: ModelCharge, atMillis: Long): Money? {
    val pricing = modelPricing(providerId, modelId) ?: return null
    val multiplier = if (isPeakWindow(atMillis)) pricing.peakMultiplier else 1.0
    val prompt = charge.promptTokens.coerceAtLeast(0)
    val hit = charge.cacheHitTokens.coerceIn(0, prompt)
    val miss = (prompt - hit).coerceAtLeast(0)
    val output = charge.completionTokens.coerceAtLeast(0)
    val amount = (hit * pricing.cacheHit + miss * pricing.cacheMiss + output * pricing.output) *
        multiplier / 1_000_000.0
    return Money(amount, pricing.currency)
}

fun modelCost(providerId: String, modelId: String, charge: ModelCharge, at: Instant): Money? =
    modelCost(providerId, modelId, charge, at.toEpochMilli())

/** Cached share of prompt tokens as a 0-100 percentage. */
fun cacheHitRate(cacheTokens: Long, promptTokens: Long): Double {
    if (promptTokens <= 0L) return 0.0
    return (cacheTokens.toDouble() / promptTokens.toDouble() * 100.0).coerceIn(0.0, 100.0)
}

/** Rounded cached share for the footer; null when the prompt token count is unknown/zero. */
fun cacheHitPercent(cacheTokens: Long, promptTokens: Long): Int? {
    if (promptTokens <= 0L) return null
    return ((cacheTokens.toDouble() * 100.0) / promptTokens.toDouble()).roundToInt().coerceIn(0, 100)
}

/** Known per-currency totals in deterministic currency order (CNY, then USD, then others). */
fun costParts(costs: Map<String, Double>): List<Money> {
    val ordered = CURRENCY_ORDER + costs.keys.filterNot { it in CURRENCY_ORDER }.sorted()
    return ordered.mapNotNull { currency ->
        val amount = costs[currency] ?: return@mapNotNull null
        if (!amount.isFinite()) return@mapNotNull null
        Money(amount.coerceAtLeast(0.0), currency)
    }
}

/** Compact money text with enough precision for sub-cent requests. */
fun formatMoney(cost: Double, currency: String = CURRENCY_CNY): String {
    val symbol = if (currency == CURRENCY_USD) "$" else "¥"
    if (!cost.isFinite() || cost <= 0.0) return "${symbol}0"
    val (value, decimals) = when {
        cost >= 1.0 -> (Math.round(cost * 100.0) / 100.0) to 2
        cost >= 0.01 -> (Math.round(cost * 1000.0) / 1000.0) to 3
        else -> (Math.round(cost * 10000.0) / 10000.0) to 4
    }
    return symbol + String.format(Locale.ROOT, "%.${decimals}f", value)
}

/**
 * Per-currency cost text without the outer "cost" label, including the unpriced marker when some
 * usage had no published price. Null when there is nothing to show.
 */
fun replyCostSummary(metrics: ReplyMetrics, unpricedLabel: String): String? {
    val parts = costParts(metrics.costs).map { formatMoney(it.amount, it.currency) }.toMutableList()
    if (metrics.costUnavailable) parts.add(unpricedLabel)
    return parts.takeIf { it.isNotEmpty() }?.joinToString(" · ")
}
