package app.collab.net

import app.collab.director.ModelMessageCodec
import app.collab.model.ProviderApiException
import app.collab.model.ProviderSchemaException
import app.collab.model.ModelMessage
import app.collab.model.ModelToolCall
import app.collab.provider.ProviderCatalog
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import okio.Buffer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class KimiSseAndCodecTest {
    @Test
    fun accumulatesContentReasoningIndexedToolFragmentsUsageAndFinish() {
        val accumulator = ChatSseAccumulator()
        val deltas = mutableListOf<String>()
        fun feed(payload: String) {
            val delta = accumulator.consumeData(payload)
            if (delta.content.isNotEmpty()) deltas += delta.content
        }

        feed(
            """{"choices":[{"index":0,"delta":{"content":"Hel","reasoning_content":"plan "}}]}""",
        )
        feed(
            """{"choices":[{"index":0,"delta":{"content":"lo","reasoning_content":"more"}}]}""",
        )
        feed(
            """{"choices":[{"index":0,"delta":{"content":null,"tool_calls":[""" +
                """{"index":0,"id":"call_a","type":"function","function":{"name":"todo","arguments":"{\"action\":\"li"}},""" +
                """{"index":1,"id":"call_b","type":"function","function":{"name":"project_read","arguments":"{"}}]}}]}""",
        )
        // Deliberately out-of-order fragment for the first call; accumulator appends by index.
        feed(
            """{"choices":[{"index":0,"delta":{"tool_calls":[{"index":0,"function":{"arguments":"st\"}"}}]}}]}""",
        )
        feed(
            """{"choices":[{"index":0,"delta":{"tool_calls":[{"index":1,"id":null,"function":{"arguments":"\"id\":\"d1\"}"}}]}}]}""",
        )
        feed(
            """{"choices":[{"index":0,"delta":{},"finish_reason":"tool_calls"}],"usage":{"prompt_tokens":123,"completion_tokens":45,"total_tokens":168}}""",
        )
        feed("[DONE]")

        assertEquals(listOf("Hel", "lo"), deltas)
        assertTrue(accumulator.done)
        val completion = accumulator.complete()
        assertEquals("Hello", completion.content)
        assertEquals("plan more", completion.reasoning)
        assertEquals("tool_calls", completion.finishReason)
        assertEquals(123, completion.usage?.promptTokens)
        assertEquals(45, completion.usage?.completionTokens)
        assertEquals(168, completion.usage?.totalTokens)
        assertEquals(2, completion.toolCalls.size)
        assertEquals("call_a", completion.toolCalls[0].id)
        assertEquals("todo", completion.toolCalls[0].name)
        assertEquals("""{"action":"list"}""", completion.toolCalls[0].arguments)
        assertEquals("call_b", completion.toolCalls[1].id)
        assertEquals("project_read", completion.toolCalls[1].name)
        assertEquals("""{"id":"d1"}""", completion.toolCalls[1].arguments)
    }

    @Test
    fun toolOnlyAssistantTurnHasNullContentAndReplaysReasoning() {
        val accumulator = ChatSseAccumulator()
        accumulator.consumeData(
            """{"choices":[{"index":0,"delta":{"content":null,"reasoning_content":"I should inspect the project.","tool_calls":[{"index":0,"id":"call_1","type":"function","function":{"name":"project_read","arguments":"{\"id\":\"d1\"}"}}]},"finish_reason":"tool_calls"}]}""",
        )
        val completion = accumulator.complete()
        assertNull(completion.content)
        assertEquals("I should inspect the project.", completion.reasoning)
        assertEquals(1, completion.toolCalls.size)

        val assistant = ModelMessage(
            localId = "assistant:1",
            role = "assistant",
            content = null,
            reasoningContent = "I should inspect the project.",
            toolCalls = listOf(ModelToolCall("call_1", "project_read", """{"id":"d1"}""")),
        )
        val wire = ModelMessageCodec.toWireMessages(
            systemPrompt = "sys",
            digest = "digest text",
            messages = listOf(
                ModelMessage(role = "user", content = "read it"),
                assistant,
                ModelMessage(
                    role = "tool",
                    content = """{"id":"d1","content":"hello"}""",
                    toolCallId = "call_1",
                    name = "project_read",
                ),
            ),
        )
        val system = wire[0].jsonObject
        assertTrue(system["content"]!!.jsonPrimitive.content.contains("digest text"))
        assertTrue(system["content"]!!.jsonPrimitive.content.contains("sys"))

        val assistantJson = wire[2].jsonObject
        assertEquals("assistant", assistantJson["role"]!!.jsonPrimitive.content)
        assertTrue("content key must exist", assistantJson.containsKey("content"))
        assertEquals(JsonNull, assistantJson["content"])
        assertEquals("I should inspect the project.", assistantJson["reasoning_content"]!!.jsonPrimitive.content)
        val call = assistantJson["tool_calls"]!!.jsonArray[0].jsonObject
        assertEquals("call_1", call["id"]!!.jsonPrimitive.content)
        assertEquals("function", call["type"]!!.jsonPrimitive.content)
        assertEquals("project_read", call["function"]!!.jsonObject["name"]!!.jsonPrimitive.content)
        assertEquals("""{"id":"d1"}""", call["function"]!!.jsonObject["arguments"]!!.jsonPrimitive.content)

        val toolJson = wire[3].jsonObject
        assertEquals("tool", toolJson["role"]!!.jsonPrimitive.content)
        assertEquals("call_1", toolJson["tool_call_id"]!!.jsonPrimitive.content)
        assertFalse("tool results omit provider-specific name", toolJson.containsKey("name"))
    }

    @Test
    fun openCodeReplayUsesDotToolPlaceholderAndDropsToolName() {
        val provider = ProviderCatalog.require(ProviderCatalog.OPENCODE_GO)
        val assistant = ModelMessage(
            role = "assistant",
            content = null,
            reasoningContent = "plan",
            toolCalls = listOf(ModelToolCall("call_1", "todo", "{}")),
        )
        val wire = ModelMessageCodec.toWireMessage(assistant, provider)!!
        assertEquals(".", wire["content"]!!.jsonPrimitive.content)
        assertEquals("plan", wire["reasoning_content"]!!.jsonPrimitive.content)
        val tool = ModelMessageCodec.toWireMessage(
            ModelMessage(
                role = "tool",
                content = "{}",
                toolCallId = "call_1",
                name = "todo",
            ),
            provider,
        )!!
        assertFalse(tool.containsKey("name"))
        assertTrue(tool.containsKey("reasoning_content").not())
    }

    @Test
    fun normalAssistantReplayKeepsContentAndReasoning() {
        val message = ModelMessage(
            role = "assistant",
            content = "Final answer",
            reasoningContent = "short reason",
        )
        val wire = ModelMessageCodec.toWireMessage(message)!!
        assertEquals(JsonPrimitive("Final answer"), wire["content"])
        assertEquals(JsonPrimitive("short reason"), wire["reasoning_content"])
    }

    @Test
    fun inStreamErrorThrowsApiExceptionWithoutSchemaFallback() {
        val accumulator = ChatSseAccumulator()
        val error = assertThrows(ProviderApiException::class.java) {
            accumulator.consumeData("""{"error":{"code":"invalid_model","message":"bad model"}}""")
        }
        assertEquals("invalid_model", error.code)
        assertEquals("bad model", error.message)
    }

    @Test
    fun malformedStreamPayloadsThrowSchemaErrors() {
        assertThrows(ProviderSchemaException::class.java) {
            ChatSseAccumulator().consumeData("not json")
        }
        assertThrows(ProviderSchemaException::class.java) {
            ChatSseAccumulator().consumeData("""{"choices":[{"delta":{"tool_calls":[{"id":"x"}]}}]}""")
        }
        assertThrows(ProviderSchemaException::class.java) {
            ChatSseAccumulator().consumeData("""{"hello":"world"}""")
        }
        assertThrows(ProviderSchemaException::class.java) {
            ChatSseAccumulator().complete()
        }
    }

    @Test
    fun sseReaderHandlesCommentsMultilineDataAndMissingTrailingBlankLine() {
        val buffer = Buffer().writeUtf8(
            ": keepalive\n" +
                "event: message\n" +
                "data: {\"a\":1}\n" +
                "data: {\"b\":2}\n" +
                "\n" +
                "data: [DONE]",
        )
        val reader = SseEventReader(buffer)
        assertEquals("{\"a\":1}\n{\"b\":2}", reader.nextData())
        assertEquals("[DONE]", reader.nextData())
        assertNull(reader.nextData())
    }

    @Test
    fun accumulatorHandlesFinishedEmptyChoicesUsageChunk() {
        val accumulator = ChatSseAccumulator()
        accumulator.consumeData("""{"choices":[{"index":0,"delta":{"content":"hi"},"finish_reason":"stop"}]}""")
        accumulator.consumeData("""{"choices":[],"usage":{"prompt_tokens":7,"completion_tokens":1,"total_tokens":8}}""")
        val completion = accumulator.complete()
        assertEquals("hi", completion.content)
        assertEquals("stop", completion.finishReason)
        assertEquals(7, completion.usage?.promptTokens)
        assertFalse(accumulator.done)
    }

    @Test
    fun usageParsesPromptCacheTokensFromBothProviderShapes() {
        val detailsAccumulator = ChatSseAccumulator()
        detailsAccumulator.consumeData(
            """{"choices":[],"usage":{"prompt_tokens":100,"completion_tokens":5,"total_tokens":105,"prompt_tokens_details":{"cached_tokens":72}}}""",
        )
        assertEquals(72, detailsAccumulator.complete().usage?.cachedPromptTokens)

        val deepSeekAccumulator = ChatSseAccumulator()
        deepSeekAccumulator.consumeData(
            """{"choices":[],"usage":{"prompt_tokens":100,"completion_tokens":5,"total_tokens":105,"prompt_cache_hit_tokens":64}}""",
        )
        assertEquals(64, deepSeekAccumulator.complete().usage?.cachedPromptTokens)

        val noCacheAccumulator = ChatSseAccumulator()
        noCacheAccumulator.consumeData(
            """{"choices":[],"usage":{"prompt_tokens":100,"completion_tokens":5,"total_tokens":105}}""",
        )
        assertNull(noCacheAccumulator.complete().usage?.cachedPromptTokens)
    }

    @Test
    fun nullErrorFieldIsIgnoredOnNormalStreamChunk() {
        val accumulator = ChatSseAccumulator()
        accumulator.consumeData(
            """{"choices":[{"index":0,"delta":{"content":"ok"},"finish_reason":"stop"}],"error":null}""",
        )
        val completion = accumulator.complete()
        assertEquals("ok", completion.content)
        assertEquals("stop", completion.finishReason)
    }
}
