package app.collab.provider

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class QuotaPaceTest {
    @Test
    fun windowDurationsCoverKnownIds() {
        assertEquals(18_000L, QuotaPace.windowDurationSeconds("5h"))
        assertEquals(18_000L, QuotaPace.windowDurationSeconds("rolling"))
        assertEquals(18_000L, QuotaPace.windowDurationSeconds(ProviderUsageParser.ROLLING))
        assertEquals(604_800L, QuotaPace.windowDurationSeconds("7d"))
        assertEquals(604_800L, QuotaPace.windowDurationSeconds("weekly"))
        assertEquals(604_800L, QuotaPace.windowDurationSeconds(ProviderUsageParser.WEEKLY))
        assertEquals(2_592_000L, QuotaPace.windowDurationSeconds("monthly"))
        assertEquals(2_592_000L, QuotaPace.windowDurationSeconds(ProviderUsageParser.MONTHLY))
        assertNull(QuotaPace.windowDurationSeconds("requests"))
        assertNull(QuotaPace.windowDurationSeconds("tokens"))
        assertNull(QuotaPace.windowDurationSeconds("unknown"))
    }

    @Test
    fun expectedFractionTracksElapsedWindow() {
        val now = 1_000_000L
        assertEquals(0.5, QuotaPace.expectedFraction("5h", now + 9_000L, now)!!, 1e-9)
        assertEquals(0.0, QuotaPace.expectedFraction("5h", now + 18_000L, now)!!, 1e-9)
        assertEquals(0.5, QuotaPace.expectedFraction("monthly", now + 1_296_000L, now)!!, 1e-9)
        assertEquals(0.5, QuotaPace.expectedFraction("rolling", now + 9_000L, now)!!, 1e-9)
        assertEquals(0.5, QuotaPace.expectedFraction("weekly", now + 302_400L, now)!!, 1e-9)
    }

    @Test
    fun expectedFractionClampsLongMonthReset() {
        val now = 1_000_000L
        val monthPlusDay = now + 31L * 86_400L
        assertEquals(0.0, QuotaPace.expectedFraction("monthly", monthPlusDay, now)!!, 1e-9)
    }

    @Test
    fun expectedFractionIsNullWithoutUsableResetOrWindow() {
        val now = 1_000_000L
        assertNull(QuotaPace.expectedFraction("5h", null, now))
        assertNull(QuotaPace.expectedFraction("5h", now, now))
        assertNull(QuotaPace.expectedFraction("5h", now - 60L, now))
        assertNull(QuotaPace.expectedFraction("requests", now + 60L, now))
    }

    @Test
    fun burnOutEstimatesWhenFasterThanClock() {
        val secondsLeft = QuotaPace.burnOutSeconds(
            usedPercent = 80.0,
            expectedFraction = 0.5,
            elapsedWindowSeconds = 9_000L,
            remainingWindowSeconds = 9_000L,
        )
        assertTrue(secondsLeft != null && secondsLeft in 2_249L..2_250L)
    }

    @Test
    fun burnOutIgnoresSlowerThanClock() {
        assertNull(
            QuotaPace.burnOutSeconds(
                usedPercent = 30.0,
                expectedFraction = 0.5,
                elapsedWindowSeconds = 9_000L,
                remainingWindowSeconds = 9_000L,
            ),
        )
        assertNull(
            QuotaPace.burnOutSeconds(
                usedPercent = 50.0,
                expectedFraction = 0.5,
                elapsedWindowSeconds = 9_000L,
                remainingWindowSeconds = 9_000L,
            ),
        )
    }

    @Test
    fun burnOutIgnoresProjectedFinishAfterReset() {
        assertNull(
            QuotaPace.burnOutSeconds(
                usedPercent = 60.0,
                expectedFraction = 0.5,
                elapsedWindowSeconds = 9_000L,
                remainingWindowSeconds = 3_600L,
            ),
        )
        assertEquals(
            6_000L,
            QuotaPace.burnOutSeconds(
                usedPercent = 60.0,
                expectedFraction = 0.5,
                elapsedWindowSeconds = 9_000L,
                remainingWindowSeconds = 9_000L,
            ),
        )
    }

    @Test
    fun burnOutSkipsExtremeUsageAndEarlyClock() {
        assertNull(
            QuotaPace.burnOutSeconds(0.0, 0.5, 9_000L, 9_000L),
        )
        assertNull(
            QuotaPace.burnOutSeconds(99.5, 0.5, 9_000L, 9_000L),
        )
        assertNull(
            QuotaPace.burnOutSeconds(100.0, 0.5, 9_000L, 9_000L),
        )
        assertNull(
            QuotaPace.burnOutSeconds(80.0, 0.04, 900L, 17_100L),
        )
        assertNull(
            QuotaPace.burnOutSeconds(99.0, 0.99, 17_820L, 180L),
        )
    }

    @Test
    fun formatDurationMatchesCountdownStyle() {
        assertEquals("<1m", QuotaPace.formatDuration(45L))
        assertEquals("1m", QuotaPace.formatDuration(60L))
        assertEquals("5m", QuotaPace.formatDuration(300L))
        assertEquals("1h", QuotaPace.formatDuration(3_600L))
        assertEquals("1h20m", QuotaPace.formatDuration(4_800L))
        assertEquals("1d", QuotaPace.formatDuration(86_400L))
        assertEquals("1d2h", QuotaPace.formatDuration(93_600L))
    }

    @Test
    fun parseResetEpochSecondsHandlesIsoForms() {
        assertEquals(1_767_225_600L, QuotaPace.parseResetEpochSeconds("2026-01-01T00:00:00Z"))
        assertEquals(
            1_767_225_600L,
            QuotaPace.parseResetEpochSeconds("2026-01-01T08:00:00+08:00"),
        )
        assertNull(QuotaPace.parseResetEpochSeconds(null))
        assertNull(QuotaPace.parseResetEpochSeconds("   "))
        assertNull(QuotaPace.parseResetEpochSeconds("not-a-date"))
    }
}
