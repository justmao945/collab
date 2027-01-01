package app.collab.model

import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonObject

/** Provider-neutral Chat Completions models used by the Director context and transport. */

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

data class TokenUsage(
    val promptTokens: Int? = null,
    val completionTokens: Int? = null,
    val totalTokens: Int? = null,
    val cachedPromptTokens: Int? = null,
)

data class ModelCompletion(
    val content: String?,
    val reasoning: String?,
    val toolCalls: List<ModelToolCall>,
    val usage: TokenUsage?,
    val finishReason: String?,
)

data class ModelDelta(
    val content: String = "",
    val reasoning: String = "",
    val toolCallsChanged: Boolean = false,
)

data class ToolSpec(
    val name: String,
    val description: String,
    val parameters: JsonObject,
)

open class ProviderException(message: String, cause: Throwable? = null) : Exception(message, cause)

class ProviderHttpException(
    val status: Int,
    val code: String?,
    override val message: String,
) : ProviderException(message)

class ProviderSchemaException(
    message: String,
    cause: Throwable? = null,
) : ProviderException(message, cause)

class ProviderApiException(
    val code: String?,
    override val message: String,
) : ProviderException(message)

class ProviderTransportException(
    message: String,
    cause: Throwable? = null,
) : ProviderException(message, cause)
