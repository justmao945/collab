package app.collab.net

import app.collab.model.ProviderException
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull

/** Keyless Parallel/Exa MCP decoding: JSON-RPC tools/call results over JSON or streamable SSE. */

internal data class McpToolOutput(
    val structuredContent: JsonElement?,
    val texts: List<String>,
)

private val JsonLoose = Json {
    ignoreUnknownKeys = true
    isLenient = true
}

private fun jsonCandidates(raw: String): List<JsonElement> {
    val text = raw.removePrefix("\uFEFF").trim()
    if (text.isEmpty()) return emptyList()
    if (text.startsWith("{") || text.startsWith("[")) {
        return runCatching { listOf(JsonLoose.parseToJsonElement(text)) }.getOrDefault(emptyList())
    }
    val messages = mutableListOf<JsonElement>()
    val data = mutableListOf<String>()
    fun flush() {
        if (data.isEmpty()) return
        val payload = data.joinToString("\n").trim()
        data.clear()
        if (payload.isEmpty() || payload == "[DONE]") return
        runCatching { messages += JsonLoose.parseToJsonElement(payload) }
    }
    for (line in text.split(Regex("\\r?\\n"))) {
        if (line.trim().isEmpty()) {
            flush()
            continue
        }
        if (line.startsWith("data:")) data += line.substring(5).trimStart()
    }
    flush()
    return messages
}

private fun messageObjects(candidates: List<JsonElement>): List<JsonObject> {
    val out = mutableListOf<JsonObject>()
    fun add(value: JsonElement) {
        when (value) {
            is JsonArray -> value.forEach(::add)
            is JsonObject -> out += value
            else -> Unit
        }
    }
    candidates.forEach(::add)
    return out
}

private fun mcpErrorDetail(error: JsonElement?): String = when (error) {
    is JsonObject -> {
        val message = error["message"] as? JsonPrimitive
        if (message != null && message.isString) message.content else error.toString()
    }
    is JsonPrimitive -> if (error.isString) error.content else error.toString()
    else -> error?.toString() ?: "null"
}

private fun textItems(content: JsonArray?): List<String> {
    val texts = mutableListOf<String>()
    for (item in content.orEmpty()) {
        val obj = item as? JsonObject ?: continue
        if ((obj["type"] as? JsonPrimitive)?.content != "text") continue
        val text = (obj["text"] as? JsonPrimitive)?.takeIf { it.isString }?.content ?: continue
        val clean = text.replace(Regex("\\r\\n?"), "\n").trim()
        if (clean.isNotEmpty()) texts += clean
    }
    return texts
}

internal fun decodeMcpToolOutput(raw: String, requestId: String, label: String): McpToolOutput {
    val messages = messageObjects(jsonCandidates(raw))
    val message = messages.firstOrNull { obj ->
        val id = obj["id"] as? JsonPrimitive
        id != null && id.content == requestId &&
            (obj.containsKey("result") || obj.containsKey("error"))
    } ?: messages.firstOrNull { obj -> obj.containsKey("result") || obj.containsKey("error") }
        ?: throw ProviderException("$label response did not include a result or error")
    if (message.containsKey("error")) {
        throw ProviderException("$label error: ${mcpErrorDetail(message["error"])}")
    }
    val result = message["result"] as? JsonObject
        ?: throw ProviderException("$label returned an invalid MCP result")
    val content = result["content"] as? JsonArray
    val texts = textItems(content)
    val isError = (result["isError"] as? JsonPrimitive)?.booleanOrNull == true
    if (isError) {
        throw ProviderException("$label returned an error${texts.firstOrNull()?.let { ": $it" }.orEmpty()}")
    }
    val structured = if (result.containsKey("structuredContent")) {
        result["structuredContent"]?.takeUnless { it is JsonNull }
    } else {
        null
    }
    return McpToolOutput(structuredContent = structured, texts = texts)
}
