package app.collab.net

import app.collab.model.ModelDelta
import app.collab.model.ModelToolCall
import app.collab.model.ProviderApiException
import app.collab.model.ProviderSchemaException
import app.collab.model.TokenUsage
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.intOrNull

/** Reads Server-Sent Events `data:` fields, honoring blank-line event boundaries. */
class SseEventReader(private val source: okio.BufferedSource) {
    fun nextData(): String? {
        val data = StringBuilder()
        var hasData = false
        while (true) {
            val line = source.readUtf8Line() ?: return if (hasData) data.toString() else null
            if (line.isEmpty()) {
                if (hasData) return data.toString()
                continue
            }
            if (line.startsWith(":")) continue
            val colon = line.indexOf(':')
            val field = if (colon >= 0) line.substring(0, colon) else line
            if (field != "data") continue
            var value = if (colon >= 0) line.substring(colon + 1) else ""
            if (value.startsWith(" ")) value = value.substring(1)
            if (hasData) data.append('\n')
            data.append(value)
            hasData = true
        }
    }
}

/**
 * Accumulates OpenAI-compatible streaming chunks: content, reasoning_content, indexed tool_call
 * id/name/argument fragments, usage, finish_reason and in-stream errors.
 */
class ChatSseAccumulator(
    private val json: Json = Json {
        ignoreUnknownKeys = true
        isLenient = true
    },
) {
    private val content = StringBuilder()
    private val reasoning = StringBuilder()
    private val calls = sortedMapOf<Int, MutableToolCall>()
    private var usage: TokenUsage? = null
    private var finishReason: String? = null
    private var sawChoice = false
    private var sawUsage = false
    var done: Boolean = false
        private set
    val hasFinishReason: Boolean get() = finishReason?.isNotBlank() == true

    private class MutableToolCall {
        val id = StringBuilder()
        val name = StringBuilder()
        val arguments = StringBuilder()
    }

    fun consumeData(payload: String): ModelDelta {
        val trimmed = payload.trim()
        if (trimmed.isEmpty()) return ModelDelta()
        if (trimmed == "[DONE]") {
            done = true
            return ModelDelta()
        }
        val element = try {
            json.parseToJsonElement(trimmed)
        } catch (e: SerializationException) {
            throw ProviderSchemaException("Model SSE payload is not valid JSON.", e)
        } catch (e: IllegalArgumentException) {
            throw ProviderSchemaException("Model SSE payload is not valid JSON.", e)
        }
        val obj = element as? JsonObject
            ?: throw ProviderSchemaException("Model SSE payload must be a JSON object.")

        obj["error"]?.takeIf { it !is JsonNull }?.let { errorElement ->
            throw parseStreamError(errorElement)
        }

        var contentDelta = ""
        var reasoningDelta = ""
        var toolCallsChanged = false

        val usageElement = obj["usage"]
        if (usageElement is JsonObject) {
            val details = usageElement["prompt_tokens_details"] as? JsonObject
            val cachedTokens = (details?.get("cached_tokens") as? JsonPrimitive)
                ?.intOrNull
                ?.takeIf { it >= 0 }
                ?: (usageElement["prompt_cache_hit_tokens"] as? JsonPrimitive)
                    ?.intOrNull
                    ?.takeIf { it >= 0 }
            val parsed = TokenUsage(
                promptTokens = (usageElement["prompt_tokens"] as? JsonPrimitive)?.intOrNull,
                completionTokens = (usageElement["completion_tokens"] as? JsonPrimitive)?.intOrNull,
                totalTokens = (usageElement["total_tokens"] as? JsonPrimitive)?.intOrNull,
                cachedPromptTokens = cachedTokens,
            )
            usage = parsed
            sawUsage = true
        }

        val choices = obj["choices"]
        if (choices != null && choices !is JsonNull) {
            val array = choices as? JsonArray
                ?: throw ProviderSchemaException("Model SSE choices must be an array.")
            if (array.isNotEmpty()) {
                val choice = array[0] as? JsonObject
                    ?: throw ProviderSchemaException("Model SSE choice must be an object.")
                sawChoice = true
                choice["finish_reason"].stringOrNull()?.let { finishReason = it }
                val deltaObj = choice["delta"] as? JsonObject
                if (deltaObj != null) {
                    deltaObj["content"].stringOrNull()?.let { value ->
                        if (value.isNotEmpty()) {
                            content.append(value)
                            contentDelta += value
                        }
                    }
                    deltaObj["reasoning_content"].stringOrNull()?.let { value ->
                        if (value.isNotEmpty()) {
                            reasoning.append(value)
                            reasoningDelta += value
                        }
                    }
                    val toolCalls = deltaObj["tool_calls"]
                    if (toolCalls != null && toolCalls !is JsonNull) {
                        val toolArray = toolCalls as? JsonArray
                            ?: throw ProviderSchemaException("Model SSE tool_calls must be an array.")
                        for (toolElement in toolArray) {
                            val toolObj = toolElement as? JsonObject
                                ?: throw ProviderSchemaException("Model SSE tool call must be an object.")
                            val index = (toolObj["index"] as? JsonPrimitive)?.intOrNull
                                ?: throw ProviderSchemaException("Model SSE tool call is missing index.")
                            val call = calls.getOrPut(index) { MutableToolCall() }
                            toolObj["id"].stringOrNull()?.let { call.id.append(it) }
                            (toolObj["function"] as? JsonObject)?.let { function ->
                                function["name"].stringOrNull()?.let { call.name.append(it) }
                                function["arguments"].stringOrNull()?.let { call.arguments.append(it) }
                            }
                            toolCallsChanged = true
                        }
                    }
                }
            }
        }

        if (choices == null && usageElement == null) {
            throw ProviderSchemaException("Model SSE event has neither choices nor usage.")
        }
        return ModelDelta(
            content = contentDelta,
            reasoning = reasoningDelta,
            toolCallsChanged = toolCallsChanged,
        )
    }

    fun complete(): app.collab.model.ModelCompletion {
        if (!sawChoice && !sawUsage) {
            throw ProviderSchemaException("Model stream ended without any completion choices.")
        }
        val toolCalls = calls.entries.map { (_, call) ->
            ModelToolCall(
                id = call.id.toString(),
                name = call.name.toString(),
                arguments = call.arguments.toString(),
            )
        }
        return app.collab.model.ModelCompletion(
            content = content.toString().takeIf { it.isNotEmpty() },
            reasoning = reasoning.toString().takeIf { it.isNotEmpty() },
            toolCalls = toolCalls,
            usage = usage,
            finishReason = finishReason,
        )
    }

    private fun parseStreamError(element: JsonElement): ProviderApiException {
        return when (element) {
            is JsonObject -> {
                val code = element["code"]?.let(::primitiveText)
                val message = element["message"]?.let(::primitiveText)
                    ?: "Provider returned an error."
                ProviderApiException(code, message)
            }
            else -> ProviderApiException(null, element.toString())
        }
    }

    private fun primitiveText(element: JsonElement): String? {
        val primitive = element as? JsonPrimitive ?: return null
        if (primitive is JsonNull) return null
        return primitive.content
    }

    private fun JsonElement?.stringOrNull(): String? {
        val primitive = this as? JsonPrimitive ?: return null
        if (primitive is JsonNull) return null
        return if (primitive.isString) primitive.content else null
    }
}
