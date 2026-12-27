package app.collab.provider

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Test

class ProviderUsageTest {
    private fun assertInvalid(providerId: String, raw: String) {
        val error = assertThrows(ProviderUsageException::class.java) {
            ProviderUsageParser.parse(providerId, raw)
        }
        assertEquals("The provider returned invalid usage limits", error.message)
    }

    @Test
    fun catalogExposesCraftFixedUsageEndpointsOnly() {
        val kimi = ProviderCatalog.require(ProviderCatalog.KIMI_CODE)
        val openCode = ProviderCatalog.require(ProviderCatalog.OPENCODE_GO)
        assertEquals("https://api.kimi.com/coding/v1/usages", kimi.usageEndpoint)
        assertEquals("https://opencode.ai/inference/go/v1/usage", openCode.usageEndpoint)
        assertEquals("https://api.kimi.com/coding/v1/chat/completions", kimi.chatEndpoint)
        assertEquals(
            "https://opencode.ai/inference/go/openai/v1/chat/completions",
            openCode.chatEndpoint,
        )
    }

    @Test
    fun parsesOpenCodeRollingWeeklyMonthlyLimits() {
        val raw = """
            {"usage":{
              "rolling":{"status":"ok","percent":12.5,"resetsAt":"2026-12-27T15:00:00Z"},
              "weekly":{"status":"rate-limited","percent":100,"resetsAt":"2027-01-02T00:00:00Z"},
              "monthly":{"status":"ok","percent":0,"resetsAt":"2027-01-01T00:00:00Z"}
            }}
        """.trimIndent()
        val usage = ProviderUsageParser.parse(ProviderCatalog.OPENCODE_GO, raw)
        assertEquals(listOf("rolling", "weekly", "monthly"), usage.limits.map { it.id })
        assertEquals(12.5, usage.limits[0].percent, 0.0)
        assertEquals("ok", usage.limits[0].status)
        assertEquals("2026-12-27T15:00:00Z", usage.limits[0].resetsAt)
        assertEquals("rate-limited", usage.limits[1].status)
        assertEquals(true, usage.limits[1].rateLimited)
    }

    @Test
    fun rejectsInvalidOpenCodePayloads() {
        assertInvalid(ProviderCatalog.OPENCODE_GO, """{"usage":{}}""")
        assertInvalid(
            ProviderCatalog.OPENCODE_GO,
            """{"usage":{"rolling":{"status":"ok","percent":50,"resetsAt":"x"},"weekly":{"status":"ok","percent":10,"resetsAt":"y"}}}""",
        )
        assertInvalid(
            ProviderCatalog.OPENCODE_GO,
            """{"usage":{"rolling":{"status":"ok","percent":"50","resetsAt":"x"},"weekly":{"status":"ok","percent":10,"resetsAt":"y"},"monthly":{"status":"ok","percent":0,"resetsAt":"z"}}}""",
        )
        assertInvalid(
            ProviderCatalog.OPENCODE_GO,
            """{"usage":{"rolling":{"status":"ok","percent":101,"resetsAt":"x"},"weekly":{"status":"ok","percent":10,"resetsAt":"y"},"monthly":{"status":"ok","percent":0,"resetsAt":"z"}}}""",
        )
        assertInvalid(
            ProviderCatalog.OPENCODE_GO,
            """{"usage":{"rolling":{"status":"paused","percent":10,"resetsAt":"x"},"weekly":{"status":"ok","percent":10,"resetsAt":"y"},"monthly":{"status":"ok","percent":0,"resetsAt":"z"}}}""",
        )
        assertInvalid(
            ProviderCatalog.OPENCODE_GO,
            """{"usage":{"rolling":{"status":"ok","percent":10},"weekly":{"status":"ok","percent":10,"resetsAt":"y"},"monthly":{"status":"ok","percent":0,"resetsAt":"z"}}}""",
        )
    }

    @Test
    fun parsesKimiUsageRatiosResetTimesAndOmittedWindows() {
        val raw = """
            {"usages":{
              "limit_5h":{"used_ratio":0.256,"reset_time":"2026-12-27T10:00:00Z"},
              "limit_7d":null,
              "limit_month_total":{"used_ratio":"1","reset_time":null}
            }}
        """.trimIndent()
        val usage = ProviderUsageParser.parse(ProviderCatalog.KIMI_CODE, raw)
        assertEquals(listOf("rolling", "monthly"), usage.limits.map { it.id })
        assertEquals(25.6, usage.limits[0].percent, 0.0)
        assertEquals("ok", usage.limits[0].status)
        assertEquals("2026-12-27T10:00:00Z", usage.limits[0].resetsAt)
        assertEquals(100.0, usage.limits[1].percent, 0.0)
        assertEquals("rate-limited", usage.limits[1].status)
        assertNull(usage.limits[1].resetsAt)
    }

    @Test
    fun kimiAllowsEmptyUsageWindowsAndOffsetResetTimes() {
        assertEquals(emptyList<ProviderUsageLimit>(), ProviderUsageParser.parse(
            ProviderCatalog.KIMI_CODE,
            """{"usages":{}}""",
        ).limits)
        val usage = ProviderUsageParser.parse(
            ProviderCatalog.KIMI_CODE,
            """{"usages":{"limit_5h":{"used_ratio":" 0.333 ","reset_time":"2026-12-27T18:00:00+08:00"}}}""",
        )
        assertEquals(33.3, usage.limits.single().percent, 0.0)
        assertEquals("2026-12-27T18:00:00+08:00", usage.limits.single().resetsAt)
    }

    @Test
    fun rejectsInvalidKimiPayloads() {
        assertInvalid(ProviderCatalog.KIMI_CODE, """{}""")
        assertInvalid(ProviderCatalog.KIMI_CODE, """{"usages":[]}""")
        assertInvalid(
            ProviderCatalog.KIMI_CODE,
            """{"usages":{"limit_5h":{"used_ratio":1.1}}}""",
        )
        assertInvalid(
            ProviderCatalog.KIMI_CODE,
            """{"usages":{"limit_5h":{"used_ratio":-0.1}}}""",
        )
        assertInvalid(
            ProviderCatalog.KIMI_CODE,
            """{"usages":{"limit_5h":{"used_ratio":" "}}}""",
        )
        assertInvalid(
            ProviderCatalog.KIMI_CODE,
            """{"usages":{"limit_5h":{"used_ratio":0.5,"reset_time":"tomorrow"}}}""",
        )
        assertInvalid(
            ProviderCatalog.KIMI_CODE,
            """{"usages":{"limit_5h":{"used_ratio":"0.5x"}}}""",
        )
        assertInvalid(ProviderCatalog.KIMI_CODE, "not json")
    }

    @Test
    fun resetTimeFormattingFallsBackToRawUnparseableValue() {
        assertEquals("not-a-date", ProviderUsageFormat.resetTime("not-a-date"))
    }
}
