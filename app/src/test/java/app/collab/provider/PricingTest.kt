package app.collab.provider

import java.time.Instant
import java.time.LocalDateTime
import java.time.ZoneOffset
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class PricingTest {
    private fun beijing(year: Int, month: Int, day: Int, hour: Int, minute: Int): Instant =
        LocalDateTime.of(year, month, day, hour, minute).toInstant(ZoneOffset.ofHours(8))

    @Test
    fun peakWindowFollowsBeijingWeekdayHours() {
        // 2026-01-05 is a Monday, 2026-01-10 is a Saturday.
        assertTrue(isPeakWindow(beijing(2026, 1, 5, 9, 0)))
        assertTrue(isPeakWindow(beijing(2026, 1, 5, 11, 59)))
        assertFalse(isPeakWindow(beijing(2026, 1, 5, 12, 0)))
        assertTrue(isPeakWindow(beijing(2026, 1, 5, 14, 0)))
        assertFalse(isPeakWindow(beijing(2026, 1, 5, 18, 0)))
        assertTrue(isPeakWindow(beijing(2026, 1, 5, 17, 59)))
        assertFalse(isPeakWindow(beijing(2026, 1, 5, 8, 59)))
        assertFalse(isPeakWindow(beijing(2026, 1, 5, 13, 0)))
        assertFalse(isPeakWindow(beijing(2026, 1, 10, 10, 0)))
        assertFalse(isPeakWindow(beijing(2026, 1, 11, 10, 0)))
    }

    @Test
    fun peakWindowUsesUtcOffsetOfPlusEightHours() {
        // Monday 01:00 UTC is Monday 09:00 in Beijing; Monday 00:59 UTC is 08:59 Beijing.
        assertTrue(isPeakWindow(Instant.parse("2026-01-05T01:00:00Z")))
        assertFalse(isPeakWindow(Instant.parse("2026-01-05T00:59:00Z")))
    }

    @Test
    fun modelCostSubtractsCacheHitsFromPromptTokens() {
        val nonPeak = beijing(2026, 1, 5, 12, 30)
        val cost = modelCost(
            ProviderCatalog.KIMI_CODE,
            ProviderCatalog.KIMI_MODEL,
            ModelCharge(promptTokens = 1000, cacheHitTokens = 400, completionTokens = 100),
            nonPeak,
        )!!
        assertEquals("CNY", cost.currency)
        // (400*1.3 + 600*13 + 100*68) / 1e6 = 0.01512
        assertEquals(0.01512, cost.amount, 1e-12)

        val flash = modelCost(
            ProviderCatalog.KIMI_CODE,
            ProviderCatalog.KIMI_FLASH_MODEL,
            ModelCharge(promptTokens = 1000, cacheHitTokens = 400, completionTokens = 100),
            nonPeak,
        )!!
        assertEquals("CNY", flash.currency)
        // (400*0.04 + 600*2 + 100*8) / 1e6 = 0.002016
        assertEquals(0.002016, flash.amount, 1e-12)
    }

    @Test
    fun modelCostClampsCachedAndNegativeTokenCounts() {
        val nonPeak = beijing(2026, 1, 5, 12, 30)
        val clamped = modelCost(
            ProviderCatalog.KIMI_CODE,
            ProviderCatalog.KIMI_MODEL,
            ModelCharge(promptTokens = 1000, cacheHitTokens = 5000, completionTokens = 0),
            nonPeak,
        )!!
        // Cached tokens are clamped to the prompt, leaving zero cache-miss tokens: 1000*1.3/1e6.
        assertEquals(0.0013, clamped.amount, 1e-12)

        val empty = modelCost(
            ProviderCatalog.KIMI_CODE,
            ProviderCatalog.KIMI_MODEL,
            ModelCharge(promptTokens = -10, cacheHitTokens = -5, completionTokens = -1),
            nonPeak,
        )!!
        assertEquals(0.0, empty.amount, 0.0)
    }

    @Test
    fun openCodePeakWindowDoublesUsdCost() {
        val charge = ModelCharge(promptTokens = 1000, cacheHitTokens = 0, completionTokens = 100)
        val peak = modelCost(
            ProviderCatalog.OPENCODE_GO,
            ProviderCatalog.OPENCODE_GO_MODEL,
            charge,
            beijing(2026, 1, 5, 10, 0),
        )!!
        val offPeak = modelCost(
            ProviderCatalog.OPENCODE_GO,
            ProviderCatalog.OPENCODE_GO_MODEL,
            charge,
            beijing(2026, 1, 5, 12, 30),
        )!!
        assertEquals("USD", peak.currency)
        assertEquals("USD", offPeak.currency)
        // (1000*0.15 + 100*0.6) / 1e6 = 0.00021, doubled to 0.00042 during peak hours.
        assertEquals(0.00021, offPeak.amount, 1e-12)
        assertEquals(0.00042, peak.amount, 1e-12)
    }

    @Test
    fun modelCostReturnsNullForUnpricedModel() {
        val cost = modelCost(
            "unknown-provider",
            "unknown-model",
            ModelCharge(promptTokens = 1000, cacheHitTokens = 0, completionTokens = 100),
            beijing(2026, 1, 5, 10, 0),
        )
        assertNull(cost)
    }

    @Test
    fun formatMoneyUsesCraftPrecisionAndSymbols() {
        assertEquals("¥0", formatMoney(0.0))
        assertEquals("¥0", formatMoney(-1.0))
        assertEquals("¥0", formatMoney(Double.NaN))
        assertEquals("¥0", formatMoney(Double.POSITIVE_INFINITY))
        assertEquals("¥0.0012", formatMoney(0.001234))
        assertEquals("¥0.012", formatMoney(0.0123))
        assertEquals("¥1.23", formatMoney(1.234))
        assertEquals("$0", formatMoney(0.0, CURRENCY_USD))
        assertEquals("$0.500", formatMoney(0.5, CURRENCY_USD))
        assertEquals("$1.23", formatMoney(1.234, CURRENCY_USD))
    }

    @Test
    fun cacheHitPercentHandlesZeroPromptAndClampsOverflow() {
        assertNull(cacheHitPercent(400, 0))
        assertNull(cacheHitPercent(400, -5))
        assertEquals(0, cacheHitPercent(-10, 1000))
        assertEquals(40, cacheHitPercent(400, 1000))
        assertEquals(13, cacheHitPercent(125, 1000))
        assertEquals(100, cacheHitPercent(5000, 1000))
        assertEquals(0.0, cacheHitRate(400, 0), 0.0)
        assertEquals(100.0, cacheHitRate(5000, 1000), 0.0)
    }

    @Test
    fun replyCostSummaryOrdersCurrenciesAndMarksUnpricedFees() {
        val mixed = ReplyMetrics(
            durationMs = 1,
            promptTokens = 1,
            cachedTokens = 0,
            completionTokens = 1,
            costs = mapOf(CURRENCY_USD to 0.5, CURRENCY_CNY to 1.234),
        )
        assertEquals("¥1.23 · $0.500", replyCostSummary(mixed, "excl. unpriced fees"))
        assertEquals(
            "¥1.23 · $0.500 · excl. unpriced fees",
            replyCostSummary(mixed.copy(costUnavailable = true), "excl. unpriced fees"),
        )
        assertEquals(
            "excl. unpriced fees",
            replyCostSummary(mixed.copy(costs = emptyMap(), costUnavailable = true), "excl. unpriced fees"),
        )
        assertNull(replyCostSummary(mixed.copy(costs = emptyMap(), costUnavailable = false), "x"))
    }
}
