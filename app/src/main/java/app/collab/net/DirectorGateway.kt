package app.collab.net

import app.collab.model.ModelCompletion
import app.collab.model.ModelDelta
import app.collab.model.ToolSpec
import app.collab.provider.ProviderUsage
import kotlinx.serialization.json.JsonArray

/**
 * Provider-agnostic Director gateway. Every call names the active allowlisted provider and model;
 * the implementation routes chat streaming and the provider's web_search/fetch backend.
 */
interface DirectorGateway {
    suspend fun streamChat(
        providerId: String,
        modelId: String,
        apiKey: String,
        sessionId: String,
        messages: JsonArray,
        tools: List<ToolSpec>,
        reasoningEffort: String,
        onDelta: (ModelDelta) -> Unit,
    ): ModelCompletion

    suspend fun webSearch(
        providerId: String,
        apiKey: String,
        query: String,
        count: Int,
        needContent: Boolean = false,
    ): String

    suspend fun fetch(providerId: String, apiKey: String, url: String): String

    suspend fun testApiKey(providerId: String, apiKey: String, sessionId: String)

    /** Fetches account usage/limits through the same provider transport boundary as other calls. */
    suspend fun providerUsage(providerId: String, apiKey: String): ProviderUsage {
        throw UnsupportedOperationException("Provider usage is unavailable for this gateway.")
    }
}

/** One provider's web_search/fetch backend; Kimi uses its own service, OpenCode Go the public stack. */
interface ProviderWebAccess {
    suspend fun search(apiKey: String, query: String, count: Int, needContent: Boolean): String
    suspend fun fetch(apiKey: String, url: String): String
}
