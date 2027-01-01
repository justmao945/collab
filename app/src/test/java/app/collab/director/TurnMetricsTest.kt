package app.collab.director

import app.collab.model.TokenUsage
import app.collab.provider.ProviderCatalog
import java.time.LocalDateTime
import java.time.ZoneOffset
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class TurnMetricsTest {
    private val nonPeakMillis: Long =
        LocalDateTime.of(2026, 1, 5, 12, 30).toInstant(ZoneOffset.ofHours(8)).toEpochMilli()

    @Test
    fun accumulatesAcrossRoundsAndMeasuresFromTurnStart() {
        val accumulator = TurnMetricsAccumulator(turnStartedAt = 1_000L)
        accumulator.recordUsage(
            usage = TokenUsage(promptTokens = 1000, cachedPromptTokens = 400, completionTokens = 100),
            providerId = ProviderCatalog.KIMI_CODE,
            modelId = ProviderCatalog.KIMI_MODEL,
            atMillis = nonPeakMillis,
        )
        accumulator.recordUsage(
            usage = TokenUsage(promptTokens = 2000, cachedPromptTokens = 1000, completionTokens = 50),
            providerId = ProviderCatalog.KIMI_CODE,
            modelId = ProviderCatalog.KIMI_MODEL,
            atMillis = nonPeakMillis,
        )

        val metrics = accumulator.snapshot(nowMillis = 5_000L)

        assertEquals(4_000L, metrics.durationMs)
        assertEquals(3_000L, metrics.promptTokens)
        assertEquals(1_400L, metrics.cachedTokens)
        assertEquals(150L, metrics.completionTokens)
        assertFalse(metrics.costUnavailable)
        assertEquals(mapOf("CNY" to 0.03282), metrics.costs)
        assertEquals(0.03282, metrics.costs.getValue("CNY"), 1e-12)
    }

    @Test
    fun missingUsageMarksCostUnavailable() {
        val accumulator = TurnMetricsAccumulator(turnStartedAt = 100L)
        accumulator.recordUsage(
            usage = null,
            providerId = ProviderCatalog.KIMI_CODE,
            modelId = ProviderCatalog.KIMI_MODEL,
            atMillis = nonPeakMillis,
        )

        val metrics = accumulator.snapshot(nowMillis = 600L)

        assertEquals(500L, metrics.durationMs)
        assertEquals(0L, metrics.promptTokens)
        assertTrue(metrics.costUnavailable)
        assertTrue(metrics.costs.isEmpty())
    }

    @Test
    fun unpricedModelKeepsTokensAndMarksCostUnavailable() {
        val accumulator = TurnMetricsAccumulator(turnStartedAt = 0L)
        accumulator.recordUsage(
            usage = TokenUsage(promptTokens = 1000, cachedPromptTokens = 200, completionTokens = 50),
            providerId = "unknown-provider",
            modelId = "unknown-model",
            atMillis = nonPeakMillis,
        )

        val unpricedOnly = accumulator.snapshot(nowMillis = 1_000L)
        assertEquals(1000L, unpricedOnly.promptTokens)
        assertEquals(200L, unpricedOnly.cachedTokens)
        assertEquals(50L, unpricedOnly.completionTokens)
        assertTrue(unpricedOnly.costUnavailable)
        assertTrue(unpricedOnly.costs.isEmpty())

        accumulator.recordUsage(
            usage = TokenUsage(promptTokens = 1000, cachedPromptTokens = 0, completionTokens = 0),
            providerId = ProviderCatalog.KIMI_CODE,
            modelId = ProviderCatalog.KIMI_MODEL,
            atMillis = nonPeakMillis,
        )
        val mixed = accumulator.snapshot(nowMillis = 2_000L)
        assertTrue(mixed.costUnavailable)
        assertEquals(0.013, mixed.costs.getValue("CNY"), 1e-12)
    }

    @Test
    fun perCurrencyTotalsAreNeverMixed() {
        val accumulator = TurnMetricsAccumulator(turnStartedAt = 0L)
        accumulator.recordUsage(
            usage = TokenUsage(promptTokens = 1000, cachedPromptTokens = 0, completionTokens = 0),
            providerId = ProviderCatalog.KIMI_CODE,
            modelId = ProviderCatalog.KIMI_MODEL,
            atMillis = nonPeakMillis,
        )
        accumulator.recordUsage(
            usage = TokenUsage(promptTokens = 1000, cachedPromptTokens = 0, completionTokens = 0),
            providerId = ProviderCatalog.OPENCODE_GO,
            modelId = ProviderCatalog.OPENCODE_GO_MODEL,
            atMillis = nonPeakMillis,
        )

        val metrics = accumulator.snapshot(nowMillis = 1L)

        assertEquals(setOf("CNY", "USD"), metrics.costs.keys)
        assertEquals(0.013, metrics.costs.getValue("CNY"), 1e-12)
        assertEquals(0.00015, metrics.costs.getValue("USD"), 1e-12)
        assertFalse(metrics.costUnavailable)
    }

    @Test
    fun snapshotDurationNeverGoesNegative() {
        val accumulator = TurnMetricsAccumulator(turnStartedAt = 5_000L)
        assertEquals(0L, accumulator.snapshot(nowMillis = 4_000L).durationMs)
    }

    @Test
    fun replyDurationMatchesCraftPrecision() {
        assertEquals("0.0", formatReplyDuration(0L))
        assertEquals("3.4", formatReplyDuration(3_400L))
        assertEquals("3.5", formatReplyDuration(3_450L))
        assertEquals("10.0", formatReplyDuration(9_999L))
        assertEquals("10", formatReplyDuration(10_000L))
        assertEquals("12", formatReplyDuration(12_400L))
    }
}
