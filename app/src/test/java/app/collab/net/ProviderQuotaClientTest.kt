package app.collab.net

import app.collab.provider.ModelCatalog
import app.collab.provider.ProviderCatalog
import app.collab.provider.ProviderQuotaStore
import kotlinx.coroutines.test.runTest
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

class ProviderQuotaClientTest {
    private lateinit var server: MockWebServer

    @Before
    fun setUp() {
        server = MockWebServer()
        server.start()
    }

    @After
    fun tearDown() {
        runCatching { server.shutdown() }
    }

    @Test
    fun streamingResponseStoresQuotaFromFakeHeaders() = runTest {
        val store = ProviderQuotaStore()
        val client = ChatCompletionsClient(
            provider = ProviderCatalog.default,
            baseClient = OkHttpClient.Builder().build(),
            chatUrl = server.url("/coding/v1/chat/completions"),
            retryBaseDelayMs = 5L,
            onQuota = { quota -> store.update(ProviderCatalog.KIMI_CODE, quota) },
        )
        server.enqueue(
            MockResponse()
                .setHeader("Content-Type", "text/event-stream")
                .setHeader("x-ratelimit-limit-requests", "100")
                .setHeader("x-ratelimit-remaining-requests", "42")
                .setHeader("x_ratelimit_reset_requests", "1780000000")
                .setHeader("x-ratelimit-limit-tokens", "20000")
                .setHeader("x-ratelimit-remaining-tokens", "15000")
                .setHeader("anthropic-ratelimit-unified-5h-utilization", "0.25")
                .setHeader("anthropic-ratelimit-unified-5h-reset", "1775455200")
                .setBody(
                    "data: {\"choices\":[{\"index\":0,\"delta\":{\"content\":\"ok\"}," +
                        "\"finish_reason\":\"stop\"}]}\n\ndata: [DONE]\n\n",
                ),
        )
        val model = ModelCatalog.require(ProviderCatalog.KIMI_CODE, ProviderCatalog.KIMI_MODEL)
        val completion = client.streamChat(
            model = model,
            apiKey = "test-key",
            sessionId = "test-session",
            messages = kotlinx.serialization.json.JsonArray(emptyList()),
            tools = emptyList(),
            reasoningEffort = "low",
            onDelta = {},
        )
        assertEquals("ok", completion.content)
        val quota = store.quotas.value[ProviderCatalog.KIMI_CODE]
            ?: error("quota was not stored")
        assertEquals(listOf("requests", "tokens", "5h"), quota.windows.map { it.id })
        val requests = quota.windows[0]
        assertEquals(100L, requests.limit)
        assertEquals(42L, requests.remaining)
        assertEquals(1_780_000_000L, requests.resetAtEpochSeconds)
        val tokens = quota.windows[1]
        assertEquals(20_000L, tokens.limit)
        assertEquals(15_000L, tokens.remaining)
        assertNull(tokens.resetAtEpochSeconds)
        val fiveHour = quota.windows[2]
        assertTrue(fiveHour.utilization)
        assertEquals(25.0, fiveHour.percent!!, 0.001)
        assertEquals(1_775_455_200L, fiveHour.resetAtEpochSeconds)
        assertEquals(1, server.requestCount)
    }

    @Test
    fun streamingResponseWithoutQuotaHeadersLeavesStoreEmpty() = runTest {
        val store = ProviderQuotaStore()
        val client = ChatCompletionsClient(
            provider = ProviderCatalog.default,
            baseClient = OkHttpClient.Builder().build(),
            chatUrl = server.url("/coding/v1/chat/completions"),
            retryBaseDelayMs = 5L,
            onQuota = { quota -> store.update(ProviderCatalog.KIMI_CODE, quota) },
        )
        server.enqueue(
            MockResponse()
                .setHeader("Content-Type", "text/event-stream")
                .setBody(
                    "data: {\"choices\":[{\"index\":0,\"delta\":{\"content\":\"ok\"}," +
                        "\"finish_reason\":\"stop\"}]}\n\ndata: [DONE]\n\n",
                ),
        )
        client.streamChat(
            model = ModelCatalog.require(ProviderCatalog.KIMI_CODE, ProviderCatalog.KIMI_MODEL),
            apiKey = "test-key",
            sessionId = "test-session",
            messages = kotlinx.serialization.json.JsonArray(emptyList()),
            tools = emptyList(),
            reasoningEffort = "low",
            onDelta = {},
        )
        assertTrue(store.quotas.value.isEmpty())
    }
}
