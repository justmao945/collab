package app.collab.net

import app.collab.model.ModelCompletion
import app.collab.model.ModelDelta
import app.collab.model.ToolSpec
import app.collab.provider.ModelCatalog
import app.collab.provider.ModelSpec
import app.collab.provider.ProviderCatalog
import app.collab.provider.ProviderQuotaStore
import app.collab.provider.ProviderSpec
import app.collab.provider.ProviderUsage
import app.collab.provider.ProviderWebBackend
import kotlinx.serialization.json.JsonArray
import okhttp3.OkHttpClient

/** Production Director gateway over the code-owned provider and model catalogs. */
class HttpDirectorGateway internal constructor(
    private val providers: Map<String, ProviderRuntime>,
    private val usage: ProviderUsageClient,
) : DirectorGateway {
    internal data class ProviderRuntime(
        val spec: ProviderSpec,
        val chat: ChatCompletionsClient,
        val web: ProviderWebAccess,
    )

    private fun runtime(providerId: String): ProviderRuntime =
        providers[providerId]
            ?: throw IllegalArgumentException("Unsupported model provider: $providerId")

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
        val runtime = runtime(providerId)
        val model = ModelCatalog.require(runtime.spec.id, modelId)
        return runtime.chat.streamChat(
            model = model,
            apiKey = apiKey,
            sessionId = sessionId,
            messages = messages,
            tools = tools,
            reasoningEffort = reasoningEffort,
            onDelta = onDelta,
        )
    }

    override suspend fun webSearch(
        providerId: String,
        apiKey: String,
        query: String,
        count: Int,
        needContent: Boolean,
    ): String = runtime(providerId).web.search(apiKey, query, count, needContent)

    override suspend fun fetch(providerId: String, apiKey: String, url: String): String =
        runtime(providerId).web.fetch(apiKey, url)

    override suspend fun testApiKey(providerId: String, apiKey: String, sessionId: String) {
        val runtime = runtime(providerId)
        val model = ModelCatalog.resolve(runtime.spec.id, null)
        runtime.chat.testApiKey(model, apiKey, sessionId)
    }

    override suspend fun providerUsage(providerId: String, apiKey: String): ProviderUsage {
        val runtime = runtime(providerId)
        return usage.fetchUsage(runtime.spec.id, apiKey)
    }

    companion object {
        fun create(
            quotaStore: ProviderQuotaStore = ProviderQuotaStore(),
        ): HttpDirectorGateway {
            val baseClient = OkHttpClient.Builder().build()
            val providers = ProviderCatalog.providers.associate { spec ->
                val chat = ChatCompletionsClient(
                    provider = spec,
                    baseClient = baseClient,
                    onQuota = { quota -> quotaStore.update(spec.id, quota) },
                )
                val web: ProviderWebAccess = when (spec.webBackend) {
                    ProviderWebBackend.KIMI_CODE -> KimiWebAccess(
                        baseClient = baseClient,
                        userAgent = spec.userAgent,
                    )

                    ProviderWebBackend.PUBLIC -> PublicWebAccess(baseClient = baseClient)
                }
                spec.id to ProviderRuntime(spec, chat, web)
            }
            return HttpDirectorGateway(providers, ProviderUsageClient(baseClient))
        }
    }
}
