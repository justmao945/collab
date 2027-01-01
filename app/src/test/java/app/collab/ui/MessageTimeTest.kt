package app.collab.ui

import java.time.Instant
import java.time.ZoneId
import org.junit.Assert.assertEquals
import org.junit.Test

/** Deterministic checks for the local HH:mm / MM-dd HH:mm message timestamp helper. */
class MessageTimeTest {
    private val utc = ZoneId.of("UTC")

    @Test
    fun sameDayFormatsHourAndMinute() {
        val sent = Instant.parse("2027-01-01T15:42:00Z").toEpochMilli()
        val now = Instant.parse("2027-01-01T23:05:00Z").toEpochMilli()
        assertEquals("15:42", formatMessageTime(sent, utc, now))
    }

    @Test
    fun previousDayPrefersDatePrefix() {
        val sent = Instant.parse("2026-12-31T15:42:00Z").toEpochMilli()
        val now = Instant.parse("2027-01-01T00:05:00Z").toEpochMilli()
        assertEquals("12-31 15:42", formatMessageTime(sent, utc, now))
    }

    @Test
    fun sameDayUsesRequestedZone() {
        val sent = Instant.parse("2027-01-01T15:42:00Z").toEpochMilli()
        val now = Instant.parse("2027-01-01T15:50:00Z").toEpochMilli()
        assertEquals("23:42", formatMessageTime(sent, ZoneId.of("Asia/Shanghai"), now))
    }
}
