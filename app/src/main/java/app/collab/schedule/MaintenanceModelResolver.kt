package app.collab.schedule

import app.collab.data.SettingsStore
import app.collab.provider.ModelCatalog
import app.collab.provider.ModelSpec
import app.collab.provider.ProviderCatalog
import app.collab.provider.ProviderSpec
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/** Fully resolved model route for background maintenance and scheduled-task agents. */
data class MaintenanceModelTarget(
    val provider: ProviderSpec,
    val model: ModelSpec,
    val apiKey: String,
    val effort: String,
) {
    val modelLabel: String get() = model.name
}

/**
 * Resolves the scheduled-agent model route from saved settings. The configured route is used when
 * its provider has a saved API key; otherwise the other provider's flash model is tried first,
 * then the configured provider's flash model. Returns null when neither provider has a saved key.
 */
class MaintenanceModelResolver(
    private val readApiKey: suspend (String) -> String?,
    private val readConfig: suspend () -> ScheduledAgentModelConfig,
) {
    suspend fun resolve(): MaintenanceModelTarget? {
        val config = readConfig()
        val configuredProviderId = ProviderCatalog.find(config.providerId)?.id
        resolveCandidate(config.providerId, config.modelId, config.effort)?.let { return it }
        val configuredKeyPresent = configuredProviderId != null &&
            readApiKey(configuredProviderId)?.isNotBlank() == true
        for (candidate in fallbackCandidates(configuredProviderId, configuredKeyPresent)) {
            if (candidate.providerId == configuredProviderId && candidate.modelId == config.modelId) {
                continue
            }
            resolveCandidate(candidate.providerId, candidate.modelId, candidate.effort)
                ?.let { return it }
        }
        return null
    }

    private suspend fun resolveCandidate(
        providerId: String,
        modelId: String,
        effort: String,
    ): MaintenanceModelTarget? {
        val provider = ProviderCatalog.find(providerId) ?: return null
        val model = ModelCatalog.find(provider.id, modelId) ?: return null
        val apiKey = readApiKey(provider.id)?.trim()?.takeIf { it.isNotEmpty() } ?: return null
        return MaintenanceModelTarget(
            provider = provider,
            model = model,
            apiKey = apiKey,
            effort = ModelCatalog.normalizeEffort(model, effort),
        )
    }

    private fun fallbackCandidates(
        configuredProviderId: String?,
        configuredKeyPresent: Boolean,
    ): List<ScheduledAgentModelConfig> {
        val otherProvider = when (configuredProviderId) {
            ProviderCatalog.OPENCODE_GO -> KIMI_FLASH_FALLBACK
            ProviderCatalog.KIMI_CODE -> OPENCODE_GO_FLASH_FALLBACK
            else -> null
        }
        val configuredFlash = when (configuredProviderId) {
            ProviderCatalog.OPENCODE_GO -> OPENCODE_GO_FLASH_FALLBACK
            ProviderCatalog.KIMI_CODE -> KIMI_FLASH_FALLBACK
            else -> null
        }
        val preferred = if (configuredKeyPresent) {
            listOfNotNull(configuredFlash, otherProvider)
        } else {
            listOfNotNull(otherProvider, configuredFlash)
        }
        return (preferred + listOf(OPENCODE_GO_FLASH_FALLBACK, KIMI_FLASH_FALLBACK))
            .distinctBy { it.providerId to it.modelId }
    }

    companion object {
        private const val FALLBACK_EFFORT = "low"
        private val OPENCODE_GO_FLASH_FALLBACK = ScheduledAgentModelConfig(
            providerId = ProviderCatalog.OPENCODE_GO,
            modelId = ProviderCatalog.OPENCODE_GO_MODEL,
            effort = FALLBACK_EFFORT,
        )
        private val KIMI_FLASH_FALLBACK = ScheduledAgentModelConfig(
            providerId = ProviderCatalog.KIMI_CODE,
            modelId = ProviderCatalog.KIMI_FLASH_MODEL,
            effort = FALLBACK_EFFORT,
        )

        fun fromSettings(settings: SettingsStore): MaintenanceModelResolver =
            MaintenanceModelResolver(
                readApiKey = { providerId -> settings.readApiKey(providerId) },
                readConfig = { settings.getScheduledAgentModel() },
            )
    }
}

/** Keeps at most [maxChars] chars without splitting a UTF-16 surrogate pair. */
internal fun truncateSafely(text: String, maxChars: Int): String {
    if (maxChars <= 0) return ""
    if (text.length <= maxChars) return text
    var end = maxChars
    if (Character.isHighSurrogate(text[end - 1])) end -= 1
    return text.substring(0, end)
}

private val AGENT_SECRET_PATTERNS = listOf(
    Regex("(?i)\\b(?:bearer|basic)\\s+[A-Za-z0-9._~+/=-]{4,}"),
    Regex(
        "(?i)\\b(?:api[\\s_-]?key|apikey|token|secret|password|passwd|pwd|authorization|" +
            "private[\\s_-]?key)\\b\\s*[:=]\\s*\\S+",
    ),
    Regex("\\b(?:sk-[A-Za-z0-9_-]{8,}|sk-ant-[A-Za-z0-9_-]{8,}|ghp_[A-Za-z0-9]{8,}|xoxb-[A-Za-z0-9-]{8,})\\b"),
)
private val AGENT_WHITESPACE = Regex("\\s+")

/** Bounded, secret-redacted error text safe to persist into a schedule report. */
internal fun redactAgentError(summary: String, error: Throwable, secret: String = ""): String {
    var detail = error.message.orEmpty()
    if (secret.isNotBlank()) detail = detail.replace(secret, "[redacted]")
    for (pattern in AGENT_SECRET_PATTERNS) detail = pattern.replace(detail, "[redacted]")
    detail = AGENT_WHITESPACE.replace(detail, " ").trim().take(200)
    val type = error.javaClass.simpleName
    return if (detail.isEmpty()) "$summary ($type)" else "$summary ($type): $detail"
}

internal const val MAX_AGENT_TOOL_RESULT_CHARS: Int = 20_000

/** Caps a tool result JSON string while staying valid JSON for the model. */
internal fun capAgentToolResult(raw: String, maxChars: Int = MAX_AGENT_TOOL_RESULT_CHARS): String {
    if (raw.length <= maxChars) return raw
    val previewLimit = (maxChars - 300).coerceAtLeast(1)
    val capped = buildJsonObject {
        put("ok", false)
        put("error", "result_too_large")
        put("truncated", true)
        put("originalLength", raw.length)
        put("preview", truncateSafely(raw, previewLimit))
    }.toString()
    if (capped.length <= maxChars) return capped
    return buildJsonObject {
        put("ok", false)
        put("error", "result_too_large")
        put("truncated", true)
        put("originalLength", raw.length)
        put("preview", truncateSafely(raw, (maxChars / 2).coerceAtLeast(1)))
    }.toString()
}
