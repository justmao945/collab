package app.collab.net

import app.collab.model.KimiApiException
import app.collab.model.KimiDelta
import app.collab.model.KimiHttpException
import app.collab.model.KimiSchemaException
import app.collab.model.KimiTransportException
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.SocketPolicy
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

class KimiClientTest {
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

    private fun client(): KimiClient = KimiClient(
        baseClient = OkHttpClient.Builder().build(),
        chatUrl = server.url("/coding/v1/chat/completions"),
        searchUrl = server.url("/coding/v1/search"),
        fetchUrl = server.url("/coding/v1/fetch"),
        retryBaseDelayMs = 5L,
        maxTransportAttempts = 3,
    )

    private fun sse(headersAndBody: String): MockResponse =
        MockResponse()
            .setHeader("Content-Type", "text/event-stream")
            .setBody(headersAndBody)

    private fun sseJson(payload: String): MockResponse = sse("data: $payload\n\n")

    @Test
    fun streamChatSendsRequiredKimiContractAndCoalescesDeltas() = runTest {
        server.enqueue(
            sse(
                "data: {\"choices\":[{\"index\":0,\"delta\":{\"content\":\"Hi \"}}]}\n\n" +
                    "data: {\"choices\":[{\"index\":0,\"delta\":{\"content\":\"there\"},\"finish_reason\":\"stop\"}],\"usage\":{\"prompt_tokens\":10,\"completion_tokens\":2,\"total_tokens\":12}}\n\n" +
                    "data: [DONE]\n\n",
            ),
        )
        val deltas = StringBuilder()
        val messages = buildWireMessages()
        val completion = client().streamChat(
            apiKey = "secret-key",
            messages = messages,
            tools = listOf(
                app.collab.model.ToolSpec(
                    name = "todo",
                    description = "todo",
                    parameters = JsonObject(emptyMap()),
                ),
            ),
            reasoningEffort = "high",
            onDelta = { deltas.append(it.content) },
        )
        assertEquals("Hi there", completion.content)
        assertEquals(10, completion.usage?.promptTokens)
        assertEquals("Hi there", deltas.toString())

        val request = server.takeRequest()
        assertEquals("POST", request.method)
        assertEquals("/coding/v1/chat/completions", request.path)
        assertEquals("Bearer secret-key", request.getHeader("Authorization"))
        val body = SyncPayloadParser.json.parseToJsonElement(request.body.readUtf8()).jsonObject
        assertEquals("k3.1-pro", body["model"]!!.jsonPrimitive.content)
        assertTrue(body["stream"]!!.jsonPrimitive.booleanOrNull == true)
        assertTrue(body["stream_options"]!!.jsonObject["include_usage"]!!.jsonPrimitive.booleanOrNull == true)
        assertEquals("high", body["reasoning_effort"]!!.jsonPrimitive.content)
        assertEquals("auto", body["tool_choice"]!!.jsonPrimitive.content)
        assertEquals("todo", body["tools"]!!.jsonArray[0].jsonObject["function"]!!.jsonObject["name"]!!.jsonPrimitive.content)
    }

    @Test
    fun httpErrorIsNotRetried() = runTest {
        server.enqueue(
            MockResponse()
                .setResponseCode(500)
                .setBody("""{"error":{"code":"overloaded","message":"busy"}}"""),
        )
        val error = runCatching {
            client().streamChat(
                apiKey = "k",
                messages = buildWireMessages(),
                tools = emptyList(),
                reasoningEffort = "high",
                onDelta = {},
            )
        }.exceptionOrNull()
        assertTrue(error is KimiHttpException)
        assertEquals(500, (error as KimiHttpException).status)
        assertEquals("overloaded", error.code)
        assertEquals(1, server.requestCount)
    }

    @Test
    fun schemaErrorIsNotRetriedAndStreamErrorIsNotRetried() = runTest {
        server.enqueue(sse("data: not-json\n\n"))
        val schemaError = runCatching {
            client().streamChat("k", buildWireMessages(), emptyList(), "high", {})
        }.exceptionOrNull()
        assertTrue(schemaError is KimiSchemaException)
        assertEquals(1, server.requestCount)

        server.enqueue(sse("data: {\"error\":{\"code\":\"bad\",\"message\":\"nope\"}}\n\n"))
        val apiError = runCatching {
            client().streamChat("k", buildWireMessages(), emptyList(), "high", {})
        }.exceptionOrNull()
        assertTrue(apiError is KimiApiException)
        assertEquals(2, server.requestCount)
    }

    @Test
    fun transportFailureIsRetriedWithSameRequestAndBoundedAttempts() = runTest {
        server.enqueue(MockResponse().setSocketPolicy(SocketPolicy.DISCONNECT_AT_START))
        server.enqueue(MockResponse().setSocketPolicy(SocketPolicy.DISCONNECT_AT_START))
        server.enqueue(
            sse("data: {\"choices\":[{\"index\":0,\"delta\":{\"content\":\"ok\"},\"finish_reason\":\"stop\"}]}\n\n"),
        )
        val completion = client().streamChat("k", buildWireMessages(), emptyList(), "high", {})
        assertEquals("ok", completion.content)
        assertEquals(3, server.requestCount)

        repeat(3) { server.enqueue(MockResponse().setSocketPolicy(SocketPolicy.DISCONNECT_AT_START)) }
        val before = server.requestCount
        val error = runCatching {
            client().streamChat("k", buildWireMessages(), emptyList(), "high", {})
        }.exceptionOrNull()
        assertTrue(error is KimiTransportException)
        assertEquals(3, server.requestCount - before)
    }

    @Test
    fun emptySuccessfulSseBodyRetriesBeforeAnyDelta() = runTest {
        server.enqueue(sse(""))
        server.enqueue(
            sseJson("""{"choices":[{"index":0,"delta":{"content":"fresh"},"finish_reason":"stop"}]}"""),
        )
        val deltas = mutableListOf<KimiDelta>()

        val completion = client().streamChat("k", buildWireMessages(), emptyList(), "high", deltas::add)

        assertEquals("fresh", completion.content)
        assertEquals(listOf("fresh"), deltas.map { it.content })
        assertEquals(2, server.requestCount)
    }

    @Test
    fun reasoningOnlyInterruptedAttemptRetriesWithoutLeakingOldDeltas() = runTest {
        server.enqueue(
            sseJson("""{"choices":[{"index":0,"delta":{"reasoning_content":"old attempt reasoning"}}]}"""),
        )
        server.enqueue(
            sseJson(
                """{"choices":[{"index":0,"delta":{"content":"ok","reasoning_content":"fresh reasoning"},"finish_reason":"stop"}]}""",
            ),
        )
        val deltas = mutableListOf<KimiDelta>()
        val completion = client().streamChat("k", buildWireMessages(), emptyList(), "high", deltas::add)

        assertEquals("ok", completion.content)
        assertEquals("fresh reasoning", completion.reasoning)
        assertEquals(2, server.requestCount)
        assertEquals(listOf("ok"), deltas.map { it.content })
        assertTrue("failed reasoning must not reach Director", deltas.all { it.reasoning.isEmpty() })
        assertTrue(deltas.none { it.toolCallsChanged })
    }

    @Test
    fun toolFragmentInterruptedAttemptRetriesWithoutExecutingOrReplayingFragments() = runTest {
        server.enqueue(
            sseJson(
                """{"choices":[{"index":0,"delta":{"tool_calls":[{"index":0,"id":"old_call","type":"function","function":{"name":"todo","arguments":"{\"action\":\"add\"}"}}]}}]}""",
            ),
        )
        server.enqueue(
            sseJson("""{"choices":[{"index":0,"delta":{"content":"done"},"finish_reason":"stop"}]}"""),
        )
        val deltas = mutableListOf<KimiDelta>()
        val completion = client().streamChat("k", buildWireMessages(), emptyList(), "high", deltas::add)

        assertEquals("done", completion.content)
        assertTrue("failed tool call must be discarded", completion.toolCalls.isEmpty())
        assertEquals(listOf("done"), deltas.map { it.content })
        assertTrue("tool fragments must stay attempt-local", deltas.none { it.toolCallsChanged })
        assertEquals(2, server.requestCount)
    }

    @Test
    fun partialVisibleContentIsNotRetriedOrDuplicatedAndKeepsClearError() = runTest {
        server.enqueue(sseJson("""{"choices":[{"index":0,"delta":{"content":"partial"}}]}"""))
        // A valid queued response must remain untouched: restarting after visible content is unsafe.
        server.enqueue(
            sseJson("""{"choices":[{"index":0,"delta":{"content":"duplicate"},"finish_reason":"stop"}]}"""),
        )
        val deltas = mutableListOf<KimiDelta>()
        val error = runCatching {
            client().streamChat("k", buildWireMessages(), emptyList(), "high", deltas::add)
        }.exceptionOrNull()

        assertTrue(error is KimiTransportException)
        assertTrue(error!!.message!!.contains("finish reason"))
        assertEquals("one interrupted attempt only", 1, server.requestCount)
        assertEquals(listOf("partial"), deltas.map { it.content })
    }

    @Test
    fun activeCancellationDoesNotRetryOrBecomeTransportFailure() = runBlocking {
        server.enqueue(MockResponse().setSocketPolicy(SocketPolicy.DISCONNECT_AT_START))
        server.enqueue(sseJson("""{"choices":[{"index":0,"delta":{"content":"must not run"},"finish_reason":"stop"}]}"""))
        val slowRetryClient = KimiClient(
            baseClient = OkHttpClient.Builder().build(),
            chatUrl = server.url("/coding/v1/chat/completions"),
            searchUrl = server.url("/coding/v1/search"),
            fetchUrl = server.url("/coding/v1/fetch"),
            ioDispatcher = Dispatchers.IO,
            retryBaseDelayMs = 60_000L,
            maxTransportAttempts = 3,
        )
        val request = async(start = CoroutineStart.UNDISPATCHED) {
            slowRetryClient.streamChat("k", buildWireMessages(), emptyList(), "high", {})
        }
        withTimeout(5_000) {
            while (server.requestCount < 1) kotlinx.coroutines.delay(10)
        }
        withTimeout(5_000) { request.cancelAndJoin() }

        val error = runCatching { request.await() }.exceptionOrNull()
        assertTrue("cancellation must stay cancellation, got $error", error is CancellationException)
        kotlinx.coroutines.delay(100)
        assertEquals("cancelled call must not be retried", 1, server.requestCount)
    }

    @Test
    fun searchAndFetchUseVerifiedKimiContractAndValidateInputs() = runTest {
        server.enqueue(
            MockResponse().setBody(
                """{"search_results":[{"title":"Compose","url":"https://example.com","snippet":"Jetpack"}]}""",
            ),
        )
        val search = client().webSearch("key-1", "  android compose  ", 4, needContent = true)
        val results = SyncPayloadParser.json.parseToJsonElement(search).jsonObject["search_results"]!!.jsonArray
        assertEquals(1, results.size)
        assertEquals("Compose", results[0].jsonObject["title"]!!.jsonPrimitive.content)
        val searchRequest = server.takeRequest()
        assertEquals("POST", searchRequest.method)
        assertEquals("/coding/v1/search", searchRequest.path)
        assertEquals("Bearer key-1", searchRequest.getHeader("Authorization"))
        assertEquals("application/json", searchRequest.getHeader("Accept"))
        assertTrue(searchRequest.getHeader("Content-Type")!!.startsWith("application/json"))
        val searchBody = SyncPayloadParser.json.parseToJsonElement(searchRequest.body.readUtf8()).jsonObject
        assertEquals("android compose", searchBody["text_query"]!!.jsonPrimitive.content)
        assertEquals("context", searchBody["search_mode"]!!.jsonPrimitive.content)
        assertEquals(4, searchBody["links_num"]!!.jsonPrimitive.intOrNull)
        assertFalse(searchBody.containsKey("query"))
        assertFalse(searchBody.containsKey("count"))

        server.enqueue(MockResponse().setBody("""{"search_results":[]}"""))
        val links = client().webSearch("key-1", "links only", 6, needContent = false)
        assertTrue(links.contains("search_results"))
        val linksBody = SyncPayloadParser.json.parseToJsonElement(server.takeRequest().body.readUtf8()).jsonObject
        assertEquals("links", linksBody["search_mode"]!!.jsonPrimitive.content)
        assertEquals(6, linksBody["links_num"]!!.jsonPrimitive.intOrNull)

        server.enqueue(MockResponse().setBody("# Hello\npage-content"))
        val fetch = client().fetch("key-1", "https://example.com/page")
        assertTrue(fetch.contains("page-content"))
        val fetchRequest = server.takeRequest()
        assertEquals("POST", fetchRequest.method)
        assertEquals("/coding/v1/fetch", fetchRequest.path)
        assertEquals("Bearer key-1", fetchRequest.getHeader("Authorization"))
        assertEquals("text/markdown", fetchRequest.getHeader("Accept"))
        val fetchBody = SyncPayloadParser.json.parseToJsonElement(fetchRequest.body.readUtf8()).jsonObject
        assertEquals("https://example.com/page", fetchBody["url"]!!.jsonPrimitive.content)

        val before = server.requestCount
        val badScheme = runCatching { client().fetch("key-1", "file:///etc/passwd") }
        assertTrue(badScheme.isFailure)
        val blankQuery = runCatching { client().webSearch("k", "   ", 1) }
        assertTrue(blankQuery.isFailure)
        val tooLong = runCatching { client().webSearch("k", "x".repeat(513), 1) }
        assertTrue(tooLong.isFailure)
        val badCountHigh = runCatching { client().webSearch("k", "query", 7) }
        assertTrue(badCountHigh.isFailure)
        val badCountLow = runCatching { client().webSearch("k", "query", 0) }
        assertTrue(badCountLow.isFailure)
        assertEquals(before, server.requestCount)
    }

    @Test
    fun searchResponseSchemaIsValidatedSafelyWithoutRetry() = runTest {
        val malformedBodies = listOf(
            "not-json",
            """{"results":[{"title":"wrong envelope"}]}""",
            """{"search_results":"not-an-array"}""",
            """{"search_results":["not-an-object"]}""",
            """{"search_results":[{"title":123}]}""",
            """{"search_results":[{"url":{"nested":true}}]}""",
        )
        for (body in malformedBodies) {
            server.enqueue(MockResponse().setBody(body))
            val before = server.requestCount
            val error = runCatching { client().webSearch("k", "q", 5) }.exceptionOrNull()
            assertTrue("Expected KimiSchemaException for $body but got $error", error is KimiSchemaException)
            assertEquals("Schema errors must not retry", 1, server.requestCount - before)
        }

        server.enqueue(
            MockResponse().setBody(
                """{"search_results":[{"title":"one","url":"u1"},{"title":"two","url":"u2"},{"title":"three","url":"u3"}]}""",
            ),
        )
        val capped = SyncPayloadParser.json.parseToJsonElement(
            client().webSearch("k", "q", 2),
        ).jsonObject["search_results"]!!.jsonArray
        assertEquals(2, capped.size)
        assertEquals("one", capped[0].jsonObject["title"]!!.jsonPrimitive.content)
    }

    @Test
    fun oversizedSearchResultIsCappedAsJson() = runTest {
        val huge = "x".repeat(KimiClient.MAX_TOOL_RESULT_CHARS + 500)
        server.enqueue(
            MockResponse().setBody("""{"search_results":[{"title":"big","content":"$huge"}]}"""),
        )
        val result = client().webSearch("k", "q", 1)
        val obj = SyncPayloadParser.json.parseToJsonElement(result).jsonObject
        assertTrue(obj["truncated"]!!.jsonPrimitive.booleanOrNull == true)
        assertTrue(obj["content"]!!.jsonPrimitive.content.length <= KimiClient.MAX_TOOL_RESULT_CHARS)
    }

    @Test
    fun testApiKeyPerformsRealStreamRequestAndSurfacesFailure() = runTest {
        server.enqueue(
            sse("data: {\"choices\":[{\"index\":0,\"delta\":{\"content\":\"OK\"},\"finish_reason\":\"stop\"}]}\n\n"),
        )
        client().testApiKey("probe-key")
        val request = server.takeRequest()
        assertEquals("/coding/v1/chat/completions", request.path)
        assertEquals("Bearer probe-key", request.getHeader("Authorization"))
        val body = SyncPayloadParser.json.parseToJsonElement(request.body.readUtf8()).jsonObject
        assertEquals("k3.1-pro", body["model"]!!.jsonPrimitive.content)
        assertNotNull(body["messages"])

        server.enqueue(MockResponse().setResponseCode(401).setBody("""{"error":{"code":"unauthorized","message":"bad key"}}"""))
        val failure = runCatching { client().testApiKey("bad") }.exceptionOrNull()
        assertTrue(failure is KimiHttpException)
        assertEquals(401, (failure as KimiHttpException).status)
    }

    private fun buildWireMessages() = kotlinx.serialization.json.buildJsonArray {
        add(
            kotlinx.serialization.json.buildJsonObject {
                put("role", "user")
                put("content", "hello")
            },
        )
    }
}
