package app.collab.provider

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ProviderQuotaTest {
    @Test
    fun parsesCommonRateLimitRequestAndTokenHeadersWithBothSeparators() {
        val quota = ProviderQuota.parse(
            ProviderCatalog.OPENCODE_GO,
            mapOf(
                "X-RateLimit-Limit-Requests" to "1000",
                "x_ratelimit_remaining_requests" to "900",
                "x-ratelimit-reset-requests" to "1780000000",
                "x-ratelimit-limit-tokens" to "1000000",
                "x-ratelimit-remaining-tokens" to "250000",
                "x_ratelimit_reset_tokens" to "1780000000000",
            ),
        )
        assertEquals(listOf("requests", "tokens"), quota.windows.map { it.id })
        val requests = quota.windows[0]
        assertFalse(requests.utilization)
        assertEquals(1000L, requests.limit)
        assertEquals(900L, requests.remaining)
        assertEquals(1_780_000_000L, requests.resetAtEpochSeconds)
        val tokens = quota.windows[1]
        assertFalse(tokens.utilization)
        assertEquals(1_000_000L, tokens.limit)
        assertEquals(250_000L, tokens.remaining)
        assertEquals(1_780_000_000L, tokens.resetAtEpochSeconds)
    }

    @Test
    fun parsesAnthropicUnifiedUtilizationWindowsAndFallbackReset() {
        val quota = ProviderQuota.parse(
            ProviderCatalog.KIMI_CODE,
            mapOf(
                "anthropic-ratelimit-unified-5h-utilization" to "0.26",
                "anthropic-ratelimit-unified-5h-reset" to "1775455200",
                "anthropic-ratelimit-unified-7d-utilization" to "0.19",
                "anthropic-ratelimit-unified-reset" to "1775973600",
            ),
        )
        assertEquals(listOf("5h", "7d"), quota.windows.map { it.id })
        val fiveHour = quota.windows[0]
        assertTrue(fiveHour.utilization)
        assertEquals(26.0, fiveHour.percent!!, 0.001)
        assertEquals(1_775_455_200L, fiveHour.resetAtEpochSeconds)
        val weekly = quota.windows[1]
        assertTrue(weekly.utilization)
        assertEquals(19.0, weekly.percent!!, 0.001)
        assertEquals(1_775_973_600L, weekly.resetAtEpochSeconds)
    }

    @Test
    fun parsesAnthropicPerBucketCountersAndUnsuffixedFamily() {
        val anthropic = ProviderQuota.parse(
            ProviderCatalog.KIMI_CODE,
            mapOf(
                "anthropic-ratelimit-requests-limit" to "500",
                "anthropic-ratelimit-requests-remaining" to "499",
                "anthropic-ratelimit-tokens-limit" to "200000",
                "anthropic-ratelimit-tokens-reset" to "2026-12-31T12:00:00Z",
            ),
        )
        assertEquals(listOf("requests", "tokens"), anthropic.windows.map { it.id })
        assertEquals(500L, anthropic.windows[0].limit)
        assertEquals(499L, anthropic.windows[0].remaining)
        assertEquals(200_000L, anthropic.windows[1].limit)
        assertEquals(1_798_718_400L, anthropic.windows[1].resetAtEpochSeconds)

        val generic = ProviderQuota.parse(
            ProviderCatalog.OPENCODE_GO,
            mapOf(
                "x-ratelimit-limit" to "60",
                "x-ratelimit-remaining" to "59",
                "x-ratelimit-reset" to "1780000000",
            ),
        )
        assertEquals(listOf("requests"), generic.windows.map { it.id })
        assertEquals(60L, generic.windows.single().limit)
        assertEquals(59L, generic.windows.single().remaining)
    }

    @Test
    fun missingAndMalformedHeadersProduceAbsentValues() {
        assertTrue(ProviderQuota.parse(ProviderCatalog.KIMI_CODE, emptyMap()).isEmpty)
        val malformed = ProviderQuota.parse(
            ProviderCatalog.KIMI_CODE,
            mapOf(
                "x-ratelimit-limit-requests" to "not-a-number",
                "x-ratelimit-remaining-requests" to "-5",
                "x-ratelimit-reset-requests" to "1s",
                "anthropic-ratelimit-unified-5h-utilization" to "NaN",
                "anthropic-ratelimit-unified-7d-utilization" to "250",
                "x-ratelimit-limit-tokens" to "1000",
                "x-ratelimit-remaining-tokens" to "oops",
                "x-ratelimit-reset-tokens" to "not-a-date",
                "unrelated-header" to "1",
            ),
        )
        assertEquals(listOf("tokens"), malformed.windows.map { it.id })
        val tokens = malformed.windows.single()
        assertEquals(1000L, tokens.limit)
        assertNull(tokens.remaining)
        assertNull(tokens.resetAtEpochSeconds)
        assertNull(tokens.percent)
    }

    @Test
    fun mergeUsesUsageWindowsFirstInFixedOrderAndKeepsHeaderOnlyWindows() {
        val usage = ProviderUsage(
            listOf(
                ProviderUsageLimit("monthly", "ok", 3.0, "2027-01-01T00:00:00Z"),
                ProviderUsageLimit("rolling", "ok", 26.0, "2026-12-31T11:00:00Z"),
                ProviderUsageLimit("weekly", "rate-limited", 19.0, "2027-01-04T00:00:00Z"),
            ),
        )
        val header = ProviderQuota(
            listOf(
                ProviderQuotaWindow("requests", false, limit = 100, remaining = 90),
                ProviderQuotaWindow("tokens", false, limit = 2000, remaining = 1500),
                ProviderQuotaWindow("5h", true, percent = 55.0, resetAtEpochSeconds = 1L),
                ProviderQuotaWindow("7d", true, percent = 88.0, resetAtEpochSeconds = 2L),
            ),
        )
        val merged = ProviderQuota.merge(usage, header)
        assertEquals(
            listOf("rolling", "weekly", "monthly", "requests", "tokens"),
            merged.windows.map { it.id },
        )
        val rolling = merged.windows[0]
        assertEquals(26.0, rolling.percent!!, 0.001)
        assertEquals("2026-12-31T11:00:00Z", rolling.resetAtIso)
        assertFalse(rolling.rateLimited)
        val weekly = merged.windows[1]
        assertEquals(19.0, weekly.percent!!, 0.001)
        assertTrue(weekly.rateLimited)
        assertEquals(3.0, merged.windows[2].percent!!, 0.001)
        assertEquals(100L, merged.windows[3].limit)
        assertEquals(2000L, merged.windows[4].limit)
        assertTrue("usage endpoint wins over matching header windows", merged.windows.none {
            it.id == "5h" || it.id == "7d"
        })
    }

    @Test
    fun mergeHandlesEmptySourcesAndUnmatchedHeaderWindows() {
        assertTrue(ProviderQuota.merge(null, null).isEmpty)
        assertTrue(ProviderQuota.merge(ProviderUsage(emptyList()), ProviderQuota()).isEmpty)
        val headerOnly = ProviderQuota(
            listOf(ProviderQuotaWindow("5h", true, percent = 12.0, resetAtEpochSeconds = 3L)),
        )
        assertEquals(headerOnly, ProviderQuota.merge(null, headerOnly))
        val usageOnly = ProviderQuota.merge(
            ProviderUsage(listOf(ProviderUsageLimit("rolling", "ok", 26.0))),
            null,
        )
        assertEquals(listOf("rolling"), usageOnly.windows.map { it.id })
        val unmatchedHeader = ProviderQuota.merge(
            ProviderUsage(listOf(ProviderUsageLimit("rolling", "ok", 26.0))),
            ProviderQuota(
                listOf(ProviderQuotaWindow("5h", true, percent = 55.0)),
            ),
        )
        assertEquals(listOf("rolling"), unmatchedHeader.windows.map { it.id })
    }

    @Test
    fun formatsRemainingDurationAsCompactCountdown() {
        val now = 1_798_706_700L
        assertEquals("2h15m", ProviderQuotaFormat.remainingDuration(now + 2 * 3600 + 15 * 60, now))
        assertEquals("5h", ProviderQuotaFormat.remainingDuration(now + 5 * 3600, now))
        assertEquals("30m", ProviderQuotaFormat.remainingDuration(now + 30 * 60, now))
        assertEquals("<1m", ProviderQuotaFormat.remainingDuration(now + 59, now))
        assertEquals("23d4h", ProviderQuotaFormat.remainingDuration(now + 23 * 86400 + 4 * 3600, now))
        assertEquals("2d", ProviderQuotaFormat.remainingDuration(now + 2 * 86400, now))
        assertEquals("2h15m", ProviderQuotaFormat.remainingDuration("2026-12-31T11:00:00Z", now))
        assertNull(ProviderQuotaFormat.remainingDuration(now, now))
        assertNull(ProviderQuotaFormat.remainingDuration(now - 60, now))
        assertNull(ProviderQuotaFormat.remainingDuration("not-a-date", now))
    }

    @Test
    fun formatsRemainingDurationForEachQuotaRowType() {
        val now = 1_798_706_700L
        val fiveHour = ProviderQuotaWindow("5h", true, percent = 26.0, resetAtEpochSeconds = now + 8100)
        assertEquals("2h15m", ProviderQuotaFormat.remainingDuration(fiveHour.resetAtEpochSeconds!!, now))
        val weekly = ProviderQuotaWindow(
            "weekly",
            true,
            percent = 19.0,
            resetAtIso = "2026-12-31T14:45:00Z",
        )
        assertEquals("6h", ProviderQuotaFormat.remainingDuration(weekly.resetAtIso!!, now))
        val monthly = ProviderQuotaWindow(
            "monthly",
            true,
            percent = 3.0,
            resetAtIso = "2027-01-23T12:45:00Z",
        )
        assertEquals("23d4h", ProviderQuotaFormat.remainingDuration(monthly.resetAtIso!!, now))
        val requests = ProviderQuotaWindow(
            "requests",
            false,
            limit = 1000,
            remaining = 900,
            resetAtEpochSeconds = now + 2700,
        )
        assertEquals("45m", ProviderQuotaFormat.remainingDuration(requests.resetAtEpochSeconds!!, now))
        val tokens = ProviderQuotaWindow("tokens", false, limit = 1_000_000, remaining = 250_000)
        assertNull(tokens.resetAtEpochSeconds)
        assertNull(tokens.resetAtIso)
    }

    @Test
    fun resetDisplayMarksRecoveryOnlyWhenLimited() {
        val now = 1_798_706_700L
        val iso = "2026-12-31T14:45:00Z"
        val normal = ProviderQuotaFormat.resetDisplay(
            rateLimited = false,
            percent = 19.0,
            resetAtIso = iso,
            resetAtEpochSeconds = null,
            nowEpochSeconds = now,
        )!!
        assertEquals("6h", normal.countdown)
        assertFalse(normal.recovery)

        val rateLimited = ProviderQuotaFormat.resetDisplay(
            rateLimited = true,
            percent = 19.0,
            resetAtIso = iso,
            resetAtEpochSeconds = null,
            nowEpochSeconds = now,
        )!!
        assertEquals("6h", rateLimited.countdown)
        assertTrue(rateLimited.recovery)

        val reached = ProviderQuotaFormat.resetDisplay(
            rateLimited = false,
            percent = 100.0,
            resetAtIso = null,
            resetAtEpochSeconds = now + 3_600,
            nowEpochSeconds = now,
        )!!
        assertEquals("1h", reached.countdown)
        assertTrue(reached.recovery)

        assertNull(
            ProviderQuotaFormat.resetDisplay(
                rateLimited = false,
                percent = 10.0,
                resetAtIso = null,
                resetAtEpochSeconds = null,
                nowEpochSeconds = now,
            ),
        )
        assertNull(
            ProviderQuotaFormat.resetDisplay(
                rateLimited = true,
                percent = 100.0,
                resetAtIso = "not-a-date",
                resetAtEpochSeconds = now,
                nowEpochSeconds = now,
            ),
        )
        assertTrue(ProviderUsageFormat.isLimited(true, 0.0))
        assertTrue(ProviderUsageFormat.isLimited(false, 100.0))
        assertFalse(ProviderUsageFormat.isLimited(false, 99.9))
        assertFalse(ProviderUsageFormat.isLimited(false, null))
    }

    @Test
    fun storeKeepsLatestNonEmptyQuotaAndClears() {
        val store = ProviderQuotaStore()
        store.update(ProviderCatalog.KIMI_CODE, ProviderQuota())
        assertTrue(store.quotas.value.isEmpty())
        val first = ProviderQuota(
            listOf(ProviderQuotaWindow("requests", false, limit = 10, remaining = 9)),
        )
        store.update(ProviderCatalog.KIMI_CODE, first)
        assertEquals(first, store.quotas.value[ProviderCatalog.KIMI_CODE])
        store.update(ProviderCatalog.KIMI_CODE, ProviderQuota())
        assertEquals(first, store.quotas.value[ProviderCatalog.KIMI_CODE])
        store.clear()
        assertTrue(store.quotas.value.isEmpty())
    }
}
