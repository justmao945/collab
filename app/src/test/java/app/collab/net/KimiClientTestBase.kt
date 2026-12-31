package app.collab.net

import app.collab.model.ModelCompletion
import app.collab.model.ModelDelta
import app.collab.model.ToolSpec
import app.collab.provider.ModelCatalog
import app.collab.provider.ProviderCatalog
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.After
import org.junit.Before

/** Shared MockWebServer fixture and Kimi client helpers for the Kimi client tests. */
abstract class KimiClientTestBase {
    protected lateinit var server: MockWebServer

    @Before
    fun setUp() {
        server = MockWebServer()
        server.start()
    }

    @After
    fun tearDown() {
        runCatching { server.shutdown() }
    }

    protected val kimiModel = ModelCatalog.require(ProviderCatalog.KIMI_CODE, "k3.1-pro")

    protected fun client(): ChatCompletionsClient = ChatCompletionsClient(
        provider = ProviderCatalog.default,
        baseClient = OkHttpClient.Builder().build(),
        chatUrl = server.url("/coding/v1/chat/completions"),
        retryBaseDelayMs = 5L,
        maxTransportAttempts = 3,
    )

    protected fun webAccess(): KimiWebAccess = KimiWebAccess(
        baseClient = OkHttpClient.Builder().build(),
        searchUrl = server.url("/coding/v1/search"),
        fetchUrl = server.url("/coding/v1/fetch"),
        retryBaseDelayMs = 5L,
        maxTransportAttempts = 3,
    )

    protected suspend fun chat(
        client: ChatCompletionsClient,
        apiKey: String,
        messages: JsonArray,
        tools: List<ToolSpec>,
        reasoningEffort: String,
        onDelta: (ModelDelta) -> Unit,
    ): ModelCompletion = client.streamChat(
        model = kimiModel,
        apiKey = apiKey,
        sessionId = "test-session",
        messages = messages,
        tools = tools,
        reasoningEffort = reasoningEffort,
        onDelta = onDelta,
    )

    protected fun sse(headersAndBody: String): MockResponse =
        MockResponse()
            .setHeader("Content-Type", "text/event-stream")
            .setBody(headersAndBody)

    protected fun sseJson(payload: String): MockResponse = sse("data: $payload\n\n")

    protected fun buildWireMessages() = buildJsonArray {
        add(
            buildJsonObject {
                put("role", "user")
                put("content", "hello")
            },
        )
    }
}
