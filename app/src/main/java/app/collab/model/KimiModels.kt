package app.collab.model

import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonObject

/** Native Kimi chat protocol models. */

@Serializable
data class ModelToolCall(
    val id: String,
    val name: String,
    val arguments: String,
)

@Serializable
data class ModelMessage(
    val localId: String? = null,
    val role: String,
    val content: String? = null,
    val reasoningContent: String? = null,
    val toolCalls: List<ModelToolCall> = emptyList(),
    val toolCallId: String? = null,
    val name: String? = null,
    val createdAt: Long = 0,
)

data class KimiToolCall(
    val id: String,
    val name: String,
    val arguments: String,
)

data class TokenUsage(
    val promptTokens: Int? = null,
    val completionTokens: Int? = null,
    val totalTokens: Int? = null,
)

data class KimiCompletion(
    val content: String?,
    val reasoning: String?,
    val toolCalls: List<KimiToolCall>,
    val usage: TokenUsage?,
    val finishReason: String?,
)

data class KimiDelta(
    val content: String = "",
    val reasoning: String = "",
    val toolCallsChanged: Boolean = false,
)

data class ToolSpec(
    val name: String,
    val description: String,
    val parameters: JsonObject,
)

class KimiHttpException(
    val status: Int,
    val code: String?,
    override val message: String,
) : Exception(message)

class KimiSchemaException(message: String, cause: Throwable? = null) : Exception(message, cause)

class KimiApiException(
    val code: String?,
    override val message: String,
) : Exception(message)

class KimiTransportException(message: String, cause: Throwable? = null) : Exception(message, cause)
