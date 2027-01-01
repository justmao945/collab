package app.collab.director

import app.collab.model.ModelCompletion
import app.collab.model.ModelDelta
import app.collab.model.ToolSpec
import app.collab.net.DirectorGateway
import kotlinx.coroutines.CompletableDeferred
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

/** Background memory extraction prompts are answered without consuming test scripts or logs. */
internal fun maintenanceCompletion(messages: JsonArray): ModelCompletion? {
    val system = ((messages.firstOrNull() as? JsonObject)?.get("content") as? JsonPrimitive)
        ?.content.orEmpty()
    return when {
        system.contains(MEMORY_EXTRACTION_MARKER) -> ModelCompletion(
            content = """{"entries":[]}""",
            reasoning = null,
            toolCalls = emptyList(),
            usage = null,
            finishReason = "stop",
        )
        system.contains(CONTEXT_SUMMARY_MARKER) -> ModelCompletion(
            content = null,
            reasoning = null,
            toolCalls = emptyList(),
            usage = null,
            finishReason = "stop",
        )
        else -> null
    }
}

/** Scripted Director gateway whose script can be swapped between triggers. */
internal class MutableScriptKimiGateway : DirectorGateway {
    var script: List<ModelCompletion> = emptyList()
    val requests: MutableList<Triple<String, JsonArray, List<ToolSpec>>> = mutableListOf()
    val efforts: MutableList<String> = mutableListOf()
    private var call = 0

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
        requests += Triple(apiKey, messages, tools)
        efforts += reasoningEffort
        val completion = script.getOrNull(call) ?: error("No scripted completion for call $call")
        call++
        if (completion.reasoning != null) onDelta(ModelDelta(reasoning = completion.reasoning))
        if (completion.content != null) onDelta(ModelDelta(content = completion.content))
        if (completion.toolCalls.isNotEmpty()) onDelta(ModelDelta(toolCallsChanged = true))
        return completion
    }

    override suspend fun webSearch(
        providerId: String,
        apiKey: String,
        query: String,
        count: Int,
        needContent: Boolean,
    ): String = """{"search_results":[]}"""

    override suspend fun fetch(providerId: String, apiKey: String, url: String): String = """{"content":""}"""

    override suspend fun testApiKey(providerId: String, apiKey: String, sessionId: String) = Unit
}

/** Scripted gateway that records the full model route, wire messages and exposed tool names. */
internal class ScriptedAgentGateway(
    replies: List<ModelCompletion> = emptyList(),
) : DirectorGateway {
    data class Request(
        val providerId: String,
        val modelId: String,
        val apiKey: String,
        val sessionId: String,
        val reasoningEffort: String,
        val messages: JsonArray,
        val toolNames: List<String>,
    )

    var replies: ArrayDeque<ModelCompletion> = ArrayDeque(replies)
    var failAtRequest: Int? = null
    var failure: Exception = app.collab.model.ProviderTransportException("simulated failure")
    val requests: MutableList<Request> = mutableListOf()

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
        requests += Request(
            providerId = providerId,
            modelId = modelId,
            apiKey = apiKey,
            sessionId = sessionId,
            reasoningEffort = reasoningEffort,
            messages = messages,
            toolNames = tools.map { it.name },
        )
        if (failAtRequest == requests.size) throw failure
        val completion = replies.removeFirstOrNull()
            ?: error("No scripted completion for request ${requests.size}")
        if (completion.reasoning != null) onDelta(ModelDelta(reasoning = completion.reasoning))
        if (completion.content != null) onDelta(ModelDelta(content = completion.content))
        if (completion.toolCalls.isNotEmpty()) onDelta(ModelDelta(toolCallsChanged = true))
        return completion
    }

    override suspend fun webSearch(
        providerId: String,
        apiKey: String,
        query: String,
        count: Int,
        needContent: Boolean,
    ): String = """{"search_results":[]}"""

    override suspend fun fetch(providerId: String, apiKey: String, url: String): String =
        """{"content":""}"""

    override suspend fun testApiKey(providerId: String, apiKey: String, sessionId: String) = Unit
}

/** Emits partial content, then blocks until [release] completes or the coroutine is cancelled. */
internal class BlockingStreamKimiGateway(private val partial: String) : DirectorGateway {
    val started = CompletableDeferred<Unit>()
    val release = CompletableDeferred<Unit>()
    val requests: MutableList<JsonArray> = mutableListOf()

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
        if (partial.isNotEmpty()) onDelta(ModelDelta(content = partial))
        started.complete(Unit)
        release.await()
        return ModelCompletion(
            content = partial,
            reasoning = null,
            toolCalls = emptyList(),
            usage = null,
            finishReason = "stop",
        )
    }

    override suspend fun webSearch(
        providerId: String,
        apiKey: String,
        query: String,
        count: Int,
        needContent: Boolean,
    ): String = """{"search_results":[]}"""

    override suspend fun fetch(providerId: String, apiKey: String, url: String): String = """{"content":""}"""

    override suspend fun testApiKey(providerId: String, apiKey: String, sessionId: String) = Unit
}

/** Fails the first request, then answers with [answer] (used for retry tests). */
internal class FailThenAnswerKimiGateway(private val answer: String) : DirectorGateway {
    var remainingFailures = 1
    val requests: MutableList<JsonArray> = mutableListOf()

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
        if (remainingFailures > 0) {
            remainingFailures--
            throw app.collab.model.ProviderTransportException("simulated outage")
        }
        onDelta(ModelDelta(content = answer))
        return ModelCompletion(
            content = answer,
            reasoning = null,
            toolCalls = emptyList(),
            usage = null,
            finishReason = "stop",
        )
    }

    override suspend fun webSearch(
        providerId: String,
        apiKey: String,
        query: String,
        count: Int,
        needContent: Boolean,
    ): String = """{"search_results":[]}"""

    override suspend fun fetch(providerId: String, apiKey: String, url: String): String = """{"content":""}"""

    override suspend fun testApiKey(providerId: String, apiKey: String, sessionId: String) = Unit
}
