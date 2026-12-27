package app.collab.net

import app.collab.model.ModelCompletion
import app.collab.model.ModelDelta
import app.collab.model.ProviderApiException
import app.collab.model.ProviderHttpException
import app.collab.model.ProviderSchemaException
import app.collab.model.ProviderTransportException
import app.collab.model.ToolSpec
import app.collab.provider.ModelCatalog
import app.collab.provider.ProviderCatalog
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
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

    private val kimiModel = ModelCatalog.require(ProviderCatalog.KIMI_CODE, "k3.1-pro")

    private fun client(): ChatCompletionsClient = ChatCompletionsClient(
        provider = ProviderCatalog.default,
        baseClient = OkHttpClient.Builder().build(),
        chatUrl = server.url("/coding/v1/chat/completions"),
        retryBaseDelayMs = 5L,
        maxTransportAttempts = 3,
    )

    private fun webAccess(): KimiWebAccess = KimiWebAccess(
        baseClient = OkHttpClient.Builder().build(),
        searchUrl = server.url("/coding/v1/search"),
        fetchUrl = server.url("/coding/v1/fetch"),
        retryBaseDelayMs = 5L,
        maxTransportAttempts = 3,
    )

    private suspend fun chat(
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
        val completion = chat(client(),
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
    fun openCodeRequestsUseProviderSessionHeadersAndDeepSeekCompat() = runTest {
        server.enqueue(
            sse("data: {\"choices\":[{\"index\":0,\"delta\":{\"content\":\"ok\"},\"finish_reason\":\"stop\"}]}\n\n"),
        )
        val provider = ProviderCatalog.require(ProviderCatalog.OPENCODE_GO)
        val openCodeClient = ChatCompletionsClient(
            provider = provider,
            baseClient = OkHttpClient.Builder().build(),
            chatUrl = server.url("/inference/go/openai/v1/chat/completions"),
            retryBaseDelayMs = 5L,
            maxTransportAttempts = 3,
        )
        val model = ModelCatalog.require(ProviderCatalog.OPENCODE_GO, ProviderCatalog.OPENCODE_GO_MODEL)
        val messages = buildJsonArray {
            add(
                buildJsonObject {
                    put("role", "assistant")
                    put("content", ".")
                    put("reasoning_content", "replayed plan")
                    put(
                        "tool_calls",
                        buildJsonArray {
                            add(
                                buildJsonObject {
                                    put("id", "call_1")
                                    put("type", "function")
                                    put(
                                        "function",
                                        buildJsonObject {
                                            put("name", "todo")
                                            put("arguments", "{}")
                                        },
                                    )
                                },
                            )
                        },
                    )
                },
            )
            add(
                buildJsonObject {
                    put("role", "tool")
                    put("tool_call_id", "call_1")
                    put("content", "{}")
                },
            )
            add(
                buildJsonObject {
                    put("role", "user")
                    put("content", "continue")
                },
            )
        }
        val completion = openCodeClient.streamChat(
            model = model,
            apiKey = "oc-key",
            sessionId = "session-1",
            messages = messages,
            tools = listOf(ToolSpec("todo", "todo", JsonObject(emptyMap()))),
            reasoningEffort = "high",
            onDelta = {},
        )
        assertEquals("ok", completion.content)

        val request = server.takeRequest()
        assertEquals("/inference/go/openai/v1/chat/completions", request.path)
        assertEquals("Bearer oc-key", request.getHeader("Authorization"))
        assertEquals(ProviderCatalog.USER_AGENT, request.getHeader("User-Agent"))
        assertEquals("session-1", request.getHeader("x-opencode-session"))
        val body = SyncPayloadParser.json.parseToJsonElement(request.body.readUtf8()).jsonObject
        assertEquals(ProviderCatalog.OPENCODE_GO_MODEL, body["model"]!!.jsonPrimitive.content)
        assertEquals("high", body["reasoning_effort"]!!.jsonPrimitive.content)
        assertFalse("DeepSeek gateway rejects tool_choice", body.containsKey("tool_choice"))
        assertEquals("todo", body["tools"]!!.jsonArray[0].jsonObject["function"]!!.jsonObject["name"]!!.jsonPrimitive.content)
        val sent = body["messages"]!!.jsonArray
        assertEquals(".", sent[0].jsonObject["content"]!!.jsonPrimitive.content)
        assertEquals("replayed plan", sent[0].jsonObject["reasoning_content"]!!.jsonPrimitive.content)
        assertFalse(sent[1].jsonObject.containsKey("name"))
    }

    @Test
    fun httpErrorIsNotRetried() = runTest {
        server.enqueue(
            MockResponse()
                .setResponseCode(500)
                .setBody("""{"error":{"code":"overloaded","message":"busy"}}"""),
        )
        val error = runCatching {
            chat(client(),
                apiKey = "k",
                messages = buildWireMessages(),
                tools = emptyList(),
                reasoningEffort = "high",
                onDelta = {},
            )
        }.exceptionOrNull()
        assertTrue(error is ProviderHttpException)
        assertEquals(500, (error as ProviderHttpException).status)
        assertEquals("overloaded", error.code)
        assertEquals(1, server.requestCount)
    }

    @Test
    fun schemaErrorIsNotRetriedAndStreamErrorIsNotRetried() = runTest {
        server.enqueue(sse("data: not-json\n\n"))
        val schemaError = runCatching {
            chat(client(),"k", buildWireMessages(), emptyList(), "high", {})
        }.exceptionOrNull()
        assertTrue(schemaError is ProviderSchemaException)
        assertEquals(1, server.requestCount)

        server.enqueue(sse("data: {\"error\":{\"code\":\"bad\",\"message\":\"nope\"}}\n\n"))
        val apiError = runCatching {
            chat(client(),"k", buildWireMessages(), emptyList(), "high", {})
        }.exceptionOrNull()
        assertTrue(apiError is ProviderApiException)
        assertEquals(2, server.requestCount)
    }

    @Test
    fun transportFailureIsRetriedWithSameRequestAndBoundedAttempts() = runTest {
        server.enqueue(MockResponse().setSocketPolicy(SocketPolicy.DISCONNECT_AT_START))
        server.enqueue(MockResponse().setSocketPolicy(SocketPolicy.DISCONNECT_AT_START))
        server.enqueue(
            sse("data: {\"choices\":[{\"index\":0,\"delta\":{\"content\":\"ok\"},\"finish_reason\":\"stop\"}]}\n\n"),
        )
        val completion = chat(client(),"k", buildWireMessages(), emptyList(), "high", {})
        assertEquals("ok", completion.content)
        assertEquals(3, server.requestCount)

        repeat(3) { server.enqueue(MockResponse().setSocketPolicy(SocketPolicy.DISCONNECT_AT_START)) }
        val before = server.requestCount
        val error = runCatching {
            chat(client(),"k", buildWireMessages(), emptyList(), "high", {})
        }.exceptionOrNull()
        assertTrue(error is ProviderTransportException)
        assertEquals(3, server.requestCount - before)
    }

    @Test
    fun emptySuccessfulSseBodyRetriesBeforeAnyDelta() = runTest {
        server.enqueue(sse(""))
        server.enqueue(
            sseJson("""{"choices":[{"index":0,"delta":{"content":"fresh"},"finish_reason":"stop"}]}"""),
        )
        val deltas = mutableListOf<ModelDelta>()

        val completion = chat(client(),"k", buildWireMessages(), emptyList(), "high", deltas::add)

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
        val deltas = mutableListOf<ModelDelta>()
        val completion = chat(client(),"k", buildWireMessages(), emptyList(), "high", deltas::add)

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
        val deltas = mutableListOf<ModelDelta>()
        val completion = chat(client(),"k", buildWireMessages(), emptyList(), "high", deltas::add)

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
        val deltas = mutableListOf<ModelDelta>()
        val error = runCatching {
            chat(client(),"k", buildWireMessages(), emptyList(), "high", deltas::add)
        }.exceptionOrNull()

        assertTrue(error is ProviderTransportException)
        assertTrue(error!!.message!!.contains("finish reason"))
        assertEquals("one interrupted attempt only", 1, server.requestCount)
        assertEquals(listOf("partial"), deltas.map { it.content })
    }

    @Test
    fun activeCancellationDoesNotRetryOrBecomeTransportFailure() = runBlocking {
        server.enqueue(MockResponse().setSocketPolicy(SocketPolicy.DISCONNECT_AT_START))
        server.enqueue(sseJson("""{"choices":[{"index":0,"delta":{"content":"must not run"},"finish_reason":"stop"}]}"""))
        val slowRetryClient = ChatCompletionsClient(
            provider = ProviderCatalog.default,
            baseClient = OkHttpClient.Builder().build(),
            chatUrl = server.url("/coding/v1/chat/completions"),
            ioDispatcher = Dispatchers.IO,
            retryBaseDelayMs = 60_000L,
            maxTransportAttempts = 3,
        )
        val request = async(start = CoroutineStart.UNDISPATCHED) {
            chat(slowRetryClient, "k", buildWireMessages(), emptyList(), "high", {})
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
        val search = webAccess().search("key-1", "  android compose  ", 4, needContent = true)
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
        val links = webAccess().search("key-1", "links only", 6, needContent = false)
        assertTrue(links.contains("search_results"))
        val linksBody = SyncPayloadParser.json.parseToJsonElement(server.takeRequest().body.readUtf8()).jsonObject
        assertEquals("links", linksBody["search_mode"]!!.jsonPrimitive.content)
        assertEquals(6, linksBody["links_num"]!!.jsonPrimitive.intOrNull)

        server.enqueue(MockResponse().setBody("# Hello\npage-content"))
        val fetch = webAccess().fetch("key-1", "https://example.com/page")
        assertTrue(fetch.contains("page-content"))
        val fetchRequest = server.takeRequest()
        assertEquals("POST", fetchRequest.method)
        assertEquals("/coding/v1/fetch", fetchRequest.path)
        assertEquals("Bearer key-1", fetchRequest.getHeader("Authorization"))
        assertEquals("text/markdown", fetchRequest.getHeader("Accept"))
        val fetchBody = SyncPayloadParser.json.parseToJsonElement(fetchRequest.body.readUtf8()).jsonObject
        assertEquals("https://example.com/page", fetchBody["url"]!!.jsonPrimitive.content)

        val before = server.requestCount
        val badScheme = runCatching { webAccess().fetch("key-1", "file:///etc/passwd") }
        assertTrue(badScheme.isFailure)
        val blankQuery = runCatching { webAccess().search("k", "   ", 1, false) }
        assertTrue(blankQuery.isFailure)
        val tooLong = runCatching { webAccess().search("k", "x".repeat(513), 1, false) }
        assertTrue(tooLong.isFailure)
        val badCountHigh = runCatching { webAccess().search("k", "query", 7, false) }
        assertTrue(badCountHigh.isFailure)
        val badCountLow = runCatching { webAccess().search("k", "query", 0, false) }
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
            val error = runCatching { webAccess().search("k", "q", 5, false) }.exceptionOrNull()
            assertTrue("Expected ProviderSchemaException for $body but got $error", error is ProviderSchemaException)
            assertEquals("Schema errors must not retry", 1, server.requestCount - before)
        }

        server.enqueue(
            MockResponse().setBody(
                """{"search_results":[{"title":"one","url":"u1"},{"title":"two","url":"u2"},{"title":"three","url":"u3"}]}""",
            ),
        )
        val capped = SyncPayloadParser.json.parseToJsonElement(
            webAccess().search("k", "q", 2, false),
        ).jsonObject["search_results"]!!.jsonArray
        assertEquals(2, capped.size)
        assertEquals("one", capped[0].jsonObject["title"]!!.jsonPrimitive.content)
    }

    @Test
    fun oversizedSearchResultIsCappedAsJson() = runTest {
        val huge = "x".repeat(MAX_TOOL_RESULT_CHARS + 500)
        server.enqueue(
            MockResponse().setBody("""{"search_results":[{"title":"big","content":"$huge"}]}"""),
        )
        val result = webAccess().search("k", "q", 1, false)
        val obj = SyncPayloadParser.json.parseToJsonElement(result).jsonObject
        assertTrue(obj["truncated"]!!.jsonPrimitive.booleanOrNull == true)
        assertTrue(obj["content"]!!.jsonPrimitive.content.length <= MAX_TOOL_RESULT_CHARS)
    }

    @Test
    fun testApiKeyPerformsRealStreamRequestAndSurfacesFailure() = runTest {
        server.enqueue(
            sse("data: {\"choices\":[{\"index\":0,\"delta\":{\"content\":\"OK\"},\"finish_reason\":\"stop\"}]}\n\n"),
        )
        client().testApiKey(kimiModel, "probe-key", "test-session")
        val request = server.takeRequest()
        assertEquals("/coding/v1/chat/completions", request.path)
        assertEquals("Bearer probe-key", request.getHeader("Authorization"))
        val body = SyncPayloadParser.json.parseToJsonElement(request.body.readUtf8()).jsonObject
        assertEquals("k3.1-pro", body["model"]!!.jsonPrimitive.content)
        assertNotNull(body["messages"])

        server.enqueue(MockResponse().setResponseCode(401).setBody("""{"error":{"code":"unauthorized","message":"bad key"}}"""))
        val failure = runCatching { client().testApiKey(kimiModel, "bad", "test-session") }.exceptionOrNull()
        assertTrue(failure is ProviderHttpException)
        assertEquals(401, (failure as ProviderHttpException).status)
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
