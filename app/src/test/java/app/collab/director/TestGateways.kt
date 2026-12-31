package app.collab.director

import app.collab.model.ModelCompletion
import app.collab.model.ModelDelta
import app.collab.model.ToolSpec
import app.collab.net.DirectorGateway
import kotlinx.coroutines.CompletableDeferred
import kotlinx.serialization.json.JsonArray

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
