package app.collab.provider

/** How a provider serves the Director's web_search and fetch tools. */
enum class ProviderWebBackend {
    /** Fixed Kimi Code `/coding/v1/search` and `/coding/v1/fetch` endpoints using the Kimi key. */
    KIMI_CODE,

    /** Keyless public search engines and direct readable page fetch. */
    PUBLIC,
}

/** One allowlisted Director provider: endpoint, identity headers, Chat Completions compat, web. */
data class ProviderSpec(
    val id: String,
    val name: String,
    val chatEndpoint: String,
    /** Fixed allowlisted account usage/limits endpoint; null when the provider has none. */
    val usageEndpoint: String?,
    /** Provider console page where a user creates or copies an API key. */
    val keyUrl: String,
    val supportsToolChoice: Boolean,
    /** Assistant content for a tool-call turn without text; null sends `content: null`. */
    val emptyToolCallContent: String?,
    val replayReasoning: Boolean,
    /** Optional per-conversation routing header required by the gateway. */
    val sessionHeader: String?,
    val userAgent: String,
    val webBackend: ProviderWebBackend,
)

/** One allowlisted Director model under a provider. */
data class ModelSpec(
    val providerId: String,
    val modelId: String,
    val name: String,
    val efforts: List<String>,
    val defaultEffort: String,
    val contextWindowTokens: Long,
) {
    val key: String get() = "$providerId/$modelId"
}

/**
 * Fixed Director provider catalog. Production endpoints, identity headers and compat flags never
 * come from user input, the Agent Node, or stored settings.
 */
object ProviderCatalog {
    const val KIMI_CODE = "kimi-code"
    const val OPENCODE_GO = "opencode-go"

    /** Read-only child-agent executor provider on the Node; never a local Director provider. */
    const val OMP = "omp"

    const val KIMI_CHAT_ENDPOINT = "https://api.kimi.com/coding/v1/chat/completions"
    const val KIMI_SEARCH_ENDPOINT = "https://api.kimi.com/coding/v1/search"
    const val KIMI_FETCH_ENDPOINT = "https://api.kimi.com/coding/v1/fetch"
    const val KIMI_USAGE_ENDPOINT = "https://api.kimi.com/coding/v1/usages"
    const val OPENCODE_GO_CHAT_ENDPOINT =
        "https://opencode.ai/inference/go/openai/v1/chat/completions"
    const val OPENCODE_GO_USAGE_ENDPOINT = "https://opencode.ai/inference/go/v1/usage"

    /** Identifies this client to the gateways; they ask clients to use a genuine identity. */
    const val USER_AGENT = "KaiwuCraft/0.1"
    const val KIMI_MODEL = "k3.1-pro"
    const val KIMI_FLASH_MODEL = "k3.2-flash"
    const val OPENCODE_GO_MODEL = "deepseek-v4.1-flash"

    val EFFORTS: List<String> = listOf("low", "high", "max")

    val providers: List<ProviderSpec> = listOf(
        ProviderSpec(
            id = KIMI_CODE,
            name = "Kimi Code",
            chatEndpoint = KIMI_CHAT_ENDPOINT,
            usageEndpoint = KIMI_USAGE_ENDPOINT,
            keyUrl = "https://www.kimi.com/code/console",
            supportsToolChoice = true,
            // Replay the assistant message with null content and its reasoning_content, as Kimi returns it.
            emptyToolCallContent = null,
            replayReasoning = true,
            sessionHeader = null,
            userAgent = USER_AGENT,
            webBackend = ProviderWebBackend.KIMI_CODE,
        ),
        ProviderSpec(
            id = OPENCODE_GO,
            name = "OpenCode Go",
            chatEndpoint = OPENCODE_GO_CHAT_ENDPOINT,
            usageEndpoint = OPENCODE_GO_USAGE_ENDPOINT,
            keyUrl = "https://opencode.ai/console",
            // OpenCode Go forwards to DeepSeek V4, whose gateway rejects tool_choice and requires
            // non-empty content on tool-call assistant turns.
            supportsToolChoice = false,
            emptyToolCallContent = ".",
            replayReasoning = true,
            sessionHeader = "x-opencode-session",
            userAgent = USER_AGENT,
            webBackend = ProviderWebBackend.PUBLIC,
        ),
    )

    /** Display-only spec for Node child agents executed by omp; never in the local providers list. */
    val ompProvider: ProviderSpec = ProviderSpec(
        id = OMP,
        name = "omp",
        chatEndpoint = "",
        usageEndpoint = null,
        keyUrl = "",
        supportsToolChoice = false,
        emptyToolCallContent = null,
        replayReasoning = true,
        sessionHeader = null,
        userAgent = USER_AGENT,
        webBackend = ProviderWebBackend.PUBLIC,
    )

    private val providersById: Map<String, ProviderSpec> = providers.associateBy { it.id }
    val default: ProviderSpec = providersById.getValue(KIMI_CODE)

    fun find(id: String?): ProviderSpec? {
        val normalized = id?.trim() ?: return null
        return providersById[normalized] ?: if (normalized == OMP) ompProvider else null
    }

    /** Safe lookup used for stored settings; unknown or absent ids fall back to Kimi Code. */
    fun resolve(id: String?): ProviderSpec = find(id) ?: default

    fun require(id: String?): ProviderSpec = find(id)
        ?: throw IllegalArgumentException("Unsupported model provider: ${id.orEmpty()}")

    fun normalizeId(id: String?): String = resolve(id).id
}

/** Fixed Director model catalog; every model belongs to exactly one provider. */
object ModelCatalog {
    const val DEFAULT_PROVIDER_ID = ProviderCatalog.KIMI_CODE
    const val DEFAULT_MODEL_ID = ProviderCatalog.KIMI_MODEL

    val models: List<ModelSpec> = listOf(
        ModelSpec(
            providerId = ProviderCatalog.KIMI_CODE,
            modelId = ProviderCatalog.KIMI_MODEL,
            name = "Kimi K3.1 Pro",
            efforts = ProviderCatalog.EFFORTS,
            defaultEffort = "max",
            contextWindowTokens = 1_048_576L,
        ),
        ModelSpec(
            providerId = ProviderCatalog.KIMI_CODE,
            modelId = ProviderCatalog.KIMI_FLASH_MODEL,
            name = "Kimi K3.2 Flash",
            efforts = ProviderCatalog.EFFORTS,
            defaultEffort = "high",
            contextWindowTokens = 1_048_576L,
        ),
        ModelSpec(
            providerId = ProviderCatalog.OPENCODE_GO,
            modelId = ProviderCatalog.OPENCODE_GO_MODEL,
            name = "DeepSeek V4.1 Flash",
            efforts = ProviderCatalog.EFFORTS,
            defaultEffort = "high",
            contextWindowTokens = 1_000_000L,
        ),
    )

    private val modelsByProvider: Map<String, List<ModelSpec>> = models.groupBy { it.providerId }
    val default: ModelSpec = require(DEFAULT_PROVIDER_ID, DEFAULT_MODEL_ID)

    fun modelsFor(providerId: String): List<ModelSpec> = modelsByProvider[providerId].orEmpty()

    fun find(providerId: String?, modelId: String?): ModelSpec? {
        val provider = ProviderCatalog.find(providerId) ?: return null
        val cleanModel = modelId?.trim()
        return modelsByProvider[provider.id].orEmpty().firstOrNull { it.modelId == cleanModel }
    }

    /** Safe lookup used for stored settings; falls back to the provider's default model. */
    fun resolve(providerId: String?, modelId: String?): ModelSpec {
        val provider = ProviderCatalog.resolve(providerId)
        return find(provider.id, modelId)
            ?: modelsByProvider[provider.id]?.firstOrNull()
            ?: default
    }

    fun require(providerId: String?, modelId: String?): ModelSpec {
        val provider = ProviderCatalog.require(providerId)
        return find(provider.id, modelId)
            ?: throw IllegalArgumentException(
                "Unsupported model: ${providerId.orEmpty()}/${modelId.orEmpty()}",
            )
    }

    fun normalizeProviderId(providerId: String?): String = resolve(providerId, null).providerId

    fun normalizeModelId(providerId: String?, modelId: String?): String = resolve(providerId, modelId).modelId

    fun normalizeEffort(model: ModelSpec, effort: String?): String {
        val clean = effort?.trim().orEmpty()
        return if (clean in model.efforts) clean else model.defaultEffort
    }

    /**
     * Effort saved when the user picks [model] in the model picker. Kimi K3.2 Flash starts at its
     * high default; other models keep a valid current effort.
     */
    fun effortForModelPick(model: ModelSpec, currentEffort: String?): String =
        if (model.modelId == ProviderCatalog.KIMI_FLASH_MODEL) {
            model.defaultEffort
        } else {
            normalizeEffort(model, currentEffort)
        }
}
