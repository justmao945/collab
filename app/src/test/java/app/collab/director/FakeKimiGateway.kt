package app.collab.director

import app.collab.model.ModelCompletion
import app.collab.model.ModelDelta
import app.collab.model.ToolSpec
import app.collab.net.DirectorGateway
import kotlinx.serialization.json.JsonArray

internal class FakeKimiGateway : DirectorGateway {
    val searchCalls = mutableListOf<Triple<String, Int, Boolean>>()
    val fetchCalls = mutableListOf<String>()
    var lastKey: String? = null
    var lastProviderId: String? = null
    var searchResult = """{"search_results":[{"title":"Compose"}]}"""
    var fetchResult = """{"url":"https://example.com/page","content":"page-content"}"""

    override suspend fun streamChat(
        providerId: String,
        modelId: String,
        apiKey: String,
        sessionId: String,
        messages: JsonArray,
        tools: List<ToolSpec>,
        reasoningEffort: String,
        onDelta: (ModelDelta) -> Unit,
    ): ModelCompletion = maintenanceCompletion(messages)
        ?: throw UnsupportedOperationException("Not used by tool tests")

    override suspend fun webSearch(
        providerId: String,
        apiKey: String,
        query: String,
        count: Int,
        needContent: Boolean,
    ): String {
        lastProviderId = providerId
        lastKey = apiKey
        searchCalls += Triple(query, count, needContent)
        return searchResult
    }

    override suspend fun fetch(providerId: String, apiKey: String, url: String): String {
        lastProviderId = providerId
        lastKey = apiKey
        fetchCalls += url
        return fetchResult
    }

    override suspend fun testApiKey(providerId: String, apiKey: String, sessionId: String) = Unit
}
