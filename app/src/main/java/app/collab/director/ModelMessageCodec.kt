package app.collab.director

import app.collab.model.ModelMessage
import app.collab.model.ModelToolCall
import app.collab.provider.ProviderCatalog
import app.collab.provider.ProviderSpec
import kotlinx.serialization.decodeFromString
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/**
 * Canonical model context storage and provider-aware wire serialization.
 *
 * Reasoning content is replayed on assistant turns. Tool-only assistant turns carry the
 * provider's empty-tool content placeholder (`content: null` for Kimi Code, `"."` for OpenCode Go
 * DeepSeek turns); tool result messages carry only standard Chat Completions fields.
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
        provider: ProviderSpec = ProviderCatalog.default,
        memoryOnlyContent: Map<String, String> = emptyMap(),
    ): JsonArray = buildJsonArray {
        add(
            buildJsonObject {
                put("role", "system")
                put("content", systemContent(systemPrompt, digest))
            },
        )
        for (message in messages) {
            val override = message.localId?.let(memoryOnlyContent::get)
            val wireMessage = if (override != null && message.role == "user") {
                message.copy(content = override)
            } else {
                message
            }
            toWireMessage(wireMessage, provider)?.let(::add)
        }
    }

    fun toWireMessage(
        message: ModelMessage,
        provider: ProviderSpec = ProviderCatalog.default,
    ): JsonObject? = when (message.role) {
        "system", "user" -> buildJsonObject {
            put("role", message.role)
            put("content", message.content.orEmpty())
        }

        "assistant" -> buildJsonObject {
            put("role", "assistant")
            val toolOnly = message.toolCalls.isNotEmpty() && message.content.isNullOrEmpty()
            when {
                toolOnly -> {
                    val placeholder = provider.emptyToolCallContent
                    if (placeholder != null) {
                        put("content", placeholder)
                    } else {
                        put("content", JsonNull)
                    }
                }

                message.content == null -> put("content", JsonNull)
                else -> put("content", message.content)
            }
            if (provider.replayReasoning) {
                put("reasoning_content", message.reasoningContent.orEmpty())
            }
            if (message.toolCalls.isNotEmpty()) {
                put("tool_calls", toolCallsToWire(message.toolCalls))
            }
        }

        "tool" -> buildJsonObject {
            put("role", "tool")
            put("tool_call_id", message.toolCallId.orEmpty())
            put("content", message.content.orEmpty())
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
