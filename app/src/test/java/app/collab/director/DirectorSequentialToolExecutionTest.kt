package app.collab.director

import app.collab.data.ChatStore
import app.collab.model.ModelCompletion
import app.collab.model.ModelDelta
import app.collab.model.ModelToolCall
import app.collab.model.TokenUsage
import app.collab.model.ToolSpec
import app.collab.net.DirectorGateway
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.JsonArray
import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

class DirectorSequentialToolExecutionTest {
    @Test
    fun multipleToolCallsRunSequentiallyInModelOrderAndPersistInOrder() = runBlocking {
        val fixture = DirectorEngineFixture()
        try {
            fixture.settings.saveApiKey("director-test-key")
            val gateway = SequentialSearchGateway()
            val tools = fixture.tools(gateway)
            assertSame(
                "fixed tool schemas must be reused instead of rebuilt every model round",
                tools.specs(),
                tools.specs(),
            )
            val engine = fixture.engine(gateway, tools)
            val promptId = ChatStore.newPromptId()
            fixture.chat.appendUserPrompt(promptId, "Search twice")
            engine.enqueuePrompt(promptId)
            awaitPromptDone(engine, fixture, promptId)

            assertEquals("tool calls must not overlap", 1, gateway.maxConcurrent.get())
            assertEquals(listOf("first", "second"), gateway.searchStarts)
            assertEquals(listOf("first", "second"), gateway.searchEnds)
            assertEquals(2, gateway.requests.size)

            val loaded = fixture.context.load()
            val toolMessages = loaded.messages.filter { it.role == "tool" }
            assertEquals(listOf("c1", "c2"), toolMessages.map { it.toolCallId })
            assertTrue(toolMessages[0].content!!.contains("first"))
            assertTrue(toolMessages[1].content!!.contains("second"))
            val secondWireTools = gateway.requests[1]
                .mapNotNull { it as? kotlinx.serialization.json.JsonObject }
                .filter { it["role"]?.jsonPrimitiveContent() == "tool" }
            assertEquals(listOf("c1", "c2"), secondWireTools.map { it["tool_call_id"]?.jsonPrimitiveContent() })
        } finally {
            fixture.close()
        }
    }

    @Test
    fun cancellationWhileFirstToolRunsPreventsLaterToolFromStarting() = runBlocking {
        val fixture = DirectorEngineFixture()
        try {
            fixture.settings.saveApiKey("director-test-key")
            val firstStarted = CompletableDeferred<Unit>()
            val releaseFirst = CompletableDeferred<Unit>()
            val gateway = SequentialSearchGateway(firstStarted, releaseFirst)
            val engine = fixture.engine(gateway, fixture.tools(gateway))
            val promptId = ChatStore.newPromptId()
            fixture.chat.appendUserPrompt(promptId, "Search twice slowly")
            engine.enqueuePrompt(promptId)

            withTimeout(5_000) { firstStarted.await() }
            assertEquals(listOf("first"), gateway.searchStarts)
            engine.stopCurrent()
            withTimeout(5_000) {
                while (
                    fixture.pendingDao.getById(promptId)?.status != ChatStore.PROMPT_CANCELLED ||
                    engine.state.value.running ||
                    engine.state.value.pendingTriggers > 0
                ) {
                    delay(5)
                }
            }
            assertEquals("a cancelled batch must not start the next tool", listOf("first"), gateway.searchStarts)
            assertEquals(1, gateway.maxConcurrent.get())
            assertEquals(ChatStore.PROMPT_CANCELLED, fixture.pendingDao.getById(promptId)?.status)
        } finally {
            fixture.close()
        }
    }
}

private class SequentialSearchGateway(
    private val firstStarted: CompletableDeferred<Unit>? = null,
    private val releaseFirst: CompletableDeferred<Unit>? = null,
) : DirectorGateway {
    val requests = mutableListOf<JsonArray>()
    val searchStarts = mutableListOf<String>()
    val searchEnds = mutableListOf<String>()
    val maxConcurrent = AtomicInteger(0)
    private val active = AtomicInteger(0)
    private var streamCalls = 0

    override suspend fun streamChat(
        providerId: String,
        modelId: String,
        apiKey: String,
        sessionId: String,
        messages: JsonArray,
        tools: List<ToolSpec>,
        reasoningEffort: String,
        onDelta: (ModelDelta) -> Unit,
    ): ModelCompletion {
        maintenanceCompletion(messages)?.let { return it }
        requests += messages
        return if (streamCalls++ == 0) {
            ModelCompletion(
                content = null,
                reasoning = "Search both queries.",
                toolCalls = listOf(
                    ModelToolCall("c1", "web", """{"action":"search","query":"first"}"""),
                    ModelToolCall("c2", "web", """{"action":"search","query":"second"}"""),
                ),
                usage = TokenUsage(promptTokens = 100, completionTokens = 10, totalTokens = 110),
                finishReason = "tool_calls",
            )
        } else {
            ModelCompletion(
                content = "Both searches are done.",
                reasoning = null,
                toolCalls = emptyList(),
                usage = TokenUsage(promptTokens = 150, completionTokens = 10, totalTokens = 160),
                finishReason = "stop",
            )
        }
    }

    override suspend fun webSearch(
        providerId: String,
        apiKey: String,
        query: String,
        count: Int,
        needContent: Boolean,
    ): String {
        searchStarts += query
        val nowActive = active.incrementAndGet()
        var max = maxConcurrent.get()
        while (nowActive > max && !maxConcurrent.compareAndSet(max, nowActive)) {
            max = maxConcurrent.get()
        }
        try {
            if (releaseFirst != null) {
                if (query == "first") {
                    firstStarted?.complete(Unit)
                    releaseFirst.await()
                }
            } else {
                delay(100)
            }
            return """{"query":"$query"}"""
        } finally {
            active.decrementAndGet()
            searchEnds += query
        }
    }

    override suspend fun fetch(providerId: String, apiKey: String, url: String): String = "{}"

    override suspend fun testApiKey(providerId: String, apiKey: String, sessionId: String) = Unit
}

private fun kotlinx.serialization.json.JsonElement.jsonPrimitiveContent(): String? =
    (this as? kotlinx.serialization.json.JsonPrimitive)?.takeIf { it.isString }?.content
