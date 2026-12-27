package app.collab.net

import app.collab.provider.ProviderCatalog
import kotlinx.coroutines.runBlocking
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

class ProviderUsageGatewayTest {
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
    fun gatewayRoutesProviderUsageThroughConfiguredUsageClientOnly() = runBlocking {
        val spec = ProviderCatalog.require(ProviderCatalog.KIMI_CODE)
        val base = OkHttpClient.Builder().build()
        val usage = ProviderUsageClient(
            baseClient = base,
            endpointFor = { provider -> server.url("/usage/${provider.id}") },
        )
        val gateway = HttpDirectorGateway(
            providers = mapOf(
                spec.id to HttpDirectorGateway.ProviderRuntime(
                    spec = spec,
                    chat = ChatCompletionsClient(spec, base),
                    web = object : ProviderWebAccess {
                        override suspend fun search(
                            apiKey: String,
                            query: String,
                            count: Int,
                            needContent: Boolean,
                        ): String = error("not used")

                        override suspend fun fetch(apiKey: String, url: String): String =
                            error("not used")
                    },
                ),
            ),
            usage = usage,
        )
        server.enqueue(
            MockResponse()
                .setResponseCode(200)
                .setHeader("Content-Type", "application/json")
                .setBody(
                    """{"usages":{"limit_5h":{"used_ratio":0.4,"reset_time":"2026-12-27T10:00:00Z"}}}""",
                ),
        )

        val result = gateway.providerUsage(spec.id, "sk-gateway")
        assertEquals(40.0, result.limits.single().percent, 0.0)
        val request = server.takeRequest()
        assertEquals("GET", request.method)
        assertEquals("/usage/kimi-code", request.path)
        assertEquals("Bearer sk-gateway", request.getHeader("Authorization"))

        val unsupported = runCatching { gateway.providerUsage("unknown", "sk-gateway") }.exceptionOrNull()
        assertTrue(unsupported is IllegalArgumentException)
        assertEquals("no request for unsupported provider", 1, server.requestCount)
    }
}
