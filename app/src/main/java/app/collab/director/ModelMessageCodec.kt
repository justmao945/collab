package app.collab.director

import app.collab.model.ModelMessage
import app.collab.model.ModelToolCall
import kotlinx.serialization.decodeFromString
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/**
 * Canonical model context storage and Kimi wire serialization.
 *
 * Reasoning content is replayed on assistant turns, and tool-only assistant turns always carry an
 * explicit `content: null` alongside `tool_calls`, as required by the Kimi coding endpoint.
 */
object ModelMessageCodec {
    val StorageJson: Json = Json {
        ignoreUnknownKeys = true
        encodeDefaults = true
        explicitNulls = true
    }

    fun encode(message: ModelMessage): String = StorageJson.encodeToString(message)

    fun decode(text: String): ModelMessage = StorageJson.decodeFromString(text)

    fun systemContent(systemPrompt: String, digest: String?): String {
        val cleanDigest = digest?.trim().orEmpty()
        return if (cleanDigest.isEmpty()) {
            systemPrompt
        } else {
            "$systemPrompt\n\n[Deterministic local context digest]\n$cleanDigest"
        }
    }

    fun toWireMessages(
        systemPrompt: String,
        digest: String?,
        messages: List<ModelMessage>,
    ): JsonArray = buildJsonArray {
        add(
            buildJsonObject {
                put("role", "system")
                put("content", systemContent(systemPrompt, digest))
            },
        )
        for (message in messages) {
            toWireMessage(message)?.let(::add)
        }
    }

    fun toWireMessage(message: ModelMessage): JsonObject? = when (message.role) {
        "system", "user" -> buildJsonObject {
            put("role", message.role)
            put("content", message.content.orEmpty())
        }

        "assistant" -> buildJsonObject {
            put("role", "assistant")
            val toolOnly = message.toolCalls.isNotEmpty() && message.content.isNullOrEmpty()
            if (toolOnly || message.content == null) {
                put("content", JsonNull)
            } else {
                put("content", message.content)
            }
            val reasoning = message.reasoningContent
            if (!reasoning.isNullOrEmpty()) {
                put("reasoning_content", reasoning)
            }
            if (message.toolCalls.isNotEmpty()) {
                put("tool_calls", toolCallsToWire(message.toolCalls))
            }
        }

        "tool" -> buildJsonObject {
            put("role", "tool")
            put("tool_call_id", message.toolCallId.orEmpty())
            put("content", message.content.orEmpty())
            val name = message.name
            if (!name.isNullOrBlank()) put("name", name)
        }

        else -> null
    }

    fun toolCallsToWire(calls: List<ModelToolCall>): JsonArray = buildJsonArray {
        for (call in calls) {
            add(
                buildJsonObject {
                    put("id", call.id)
                    put("type", "function")
                    put(
                        "function",
                        buildJsonObject {
                            put("name", call.name)
                            put("arguments", call.arguments)
                        },
                    )
                },
            )
        }
    }

    fun toolResultMessage(
        localId: String,
        call: ModelToolCall,
        resultJson: String,
        createdAt: Long,
    ): ModelMessage = ModelMessage(
        localId = localId,
        role = "tool",
        content = resultJson,
        toolCallId = call.id,
        name = call.name,
        createdAt = createdAt,
    )
}
