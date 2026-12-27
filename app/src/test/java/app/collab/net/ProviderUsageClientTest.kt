package app.collab.net

import app.collab.provider.ProviderCatalog
import app.collab.provider.ProviderUsageException
import kotlinx.coroutines.runBlocking
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

class ProviderUsageClientTest {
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

    private fun client(): ProviderUsageClient = ProviderUsageClient(
        baseClient = OkHttpClient.Builder().build(),
        endpointFor = { provider -> server.url("/usage/${provider.id}") },
    )

    @Test
    fun fetchesBothProviderBackendsWithBearerHeadersAndNoKeyInUrl() = runBlocking {
        server.enqueue(
            MockResponse()
                .setResponseCode(200)
                .setHeader("Content-Type", "application/json")
                .setBody(
                    """{"usages":{"limit_5h":{"used_ratio":0.5,"reset_time":"2026-12-27T10:00:00Z"}}}""",
                ),
        )
        val kimi = client().fetchUsage(ProviderCatalog.KIMI_CODE, "kimi-secret-key")
        assertEquals(50.0, kimi.limits.single().percent, 0.0)
        val kimiRequest = server.takeRequest()
        assertEquals("GET", kimiRequest.method)
        assertEquals("/usage/kimi-code", kimiRequest.path)
        assertEquals("Bearer kimi-secret-key", kimiRequest.getHeader("Authorization"))
        assertEquals("application/json", kimiRequest.getHeader("Accept"))
        assertEquals("KaiwuCraft/0.1", kimiRequest.getHeader("User-Agent"))
        assertFalse(kimiRequest.path!!.contains("kimi-secret-key"))
        assertTrue(kimiRequest.bodySize == 0L)

        server.enqueue(
            MockResponse()
                .setResponseCode(200)
                .setBody(
                    """{"usage":{
                      "rolling":{"status":"ok","percent":10,"resetsAt":"2026-12-27T10:00:00Z"},
                      "weekly":{"status":"ok","percent":20,"resetsAt":"2027-01-01T00:00:00Z"},
                      "monthly":{"status":"rate-limited","percent":100,"resetsAt":"2027-01-01T00:00:00Z"}
                    }}""",
                ),
        )
        val openCode = client().fetchUsage(ProviderCatalog.OPENCODE_GO, "opencode-secret-key")
        assertEquals(3, openCode.limits.size)
        val openCodeRequest = server.takeRequest()
        assertEquals("/usage/opencode-go", openCodeRequest.path)
        assertEquals("Bearer opencode-secret-key", openCodeRequest.getHeader("Authorization"))
        assertEquals("KaiwuCraft/0.1", openCodeRequest.getHeader("User-Agent"))
    }

    @Test
    fun missingKeyFailsBeforeAnyRequest() = runBlocking {
        var error: ProviderUsageException? = null
        try {
            client().fetchUsage(ProviderCatalog.KIMI_CODE, "   ")
        } catch (e: ProviderUsageException) {
            error = e
        }
        assertEquals("Add an API key to see usage limits", error?.message)
        assertEquals(0, server.requestCount)
    }

    @Test
    fun providerErrorMessageIsSurfacedButKeyIsRedacted() = runBlocking {
        server.enqueue(
            MockResponse()
                .setResponseCode(401)
                .setBody("""{"error":{"message":"rejected key secret-123"}}"""),
        )
        var error: ProviderUsageException? = null
        try {
            client().fetchUsage(ProviderCatalog.KIMI_CODE, "secret-123")
        } catch (e: ProviderUsageException) {
            error = e
        }
        assertEquals(401, error?.status)
        assertEquals("rejected key [redacted]", error?.message)
        assertFalse(error!!.message!!.contains("secret-123"))
    }

    @Test
    fun usesRootMessageOrStatusFallbackForErrors() = runBlocking {
        server.enqueue(MockResponse().setResponseCode(429).setBody("""{"message":"slow down"}"""))
        var error: ProviderUsageException? = null
        try {
            client().fetchUsage(ProviderCatalog.OPENCODE_GO, "key")
        } catch (e: ProviderUsageException) {
            error = e
        }
        assertEquals("slow down", error?.message)

        server.enqueue(MockResponse().setResponseCode(500).setBody("not json"))
        error = null
        try {
            client().fetchUsage(ProviderCatalog.OPENCODE_GO, "key")
        } catch (e: ProviderUsageException) {
            error = e
        }
        assertEquals("Usage request failed (500)", error?.message)
    }

    @Test
    fun refusesRedirectsAndDoesNotForwardCredential() = runBlocking {
        server.enqueue(
            MockResponse()
                .setResponseCode(302)
                .setHeader("Location", server.url("/elsewhere").toString()),
        )
        var error: ProviderUsageException? = null
        try {
            client().fetchUsage(ProviderCatalog.KIMI_CODE, "redirect-secret")
        } catch (e: ProviderUsageException) {
            error = e
        }
        assertEquals(302, error?.status)
        assertFalse(error!!.message!!.contains("redirect-secret"))
        assertEquals(1, server.requestCount)
    }

    @Test
    fun rejectsEmptyInvalidAndUnsupportedPayloads() = runBlocking {
        server.enqueue(MockResponse().setResponseCode(200).setBody(""))
        var error: ProviderUsageException? = null
        try {
            client().fetchUsage(ProviderCatalog.KIMI_CODE, "key")
        } catch (e: ProviderUsageException) {
            error = e
        }
        assertEquals("Usage response was empty", error?.message)

        server.enqueue(MockResponse().setResponseCode(200).setBody("not json"))
        error = null
        try {
            client().fetchUsage(ProviderCatalog.KIMI_CODE, "key")
        } catch (e: ProviderUsageException) {
            error = e
        }
        assertEquals("The provider returned invalid usage limits", error?.message)

        server.enqueue(MockResponse().setResponseCode(200).setBody("{}"))
        error = null
        try {
            client().fetchUsage(ProviderCatalog.KIMI_CODE, "key")
        } catch (e: ProviderUsageException) {
            error = e
        }
        assertEquals("The provider returned invalid usage limits", error?.message)
    }
}
