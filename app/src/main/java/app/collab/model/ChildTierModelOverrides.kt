package app.collab.model

import app.collab.net.NodeJson
import app.collab.provider.ModelCatalog
import app.collab.provider.ModelSpec
import app.collab.provider.ProviderCatalog
import kotlinx.serialization.Serializable
import kotlinx.serialization.builtins.MapSerializer
import kotlinx.serialization.builtins.serializer
import kotlinx.serialization.json.jsonObject

/** Phone-local model/thinking override for one built-in child-agent tier. */
@Serializable
data class ChildTierModelOverride(
    val modelId: String,
    val effort: String,
)

/** Effective built-in tier model configuration: override when present, otherwise the Node value. */
data class EffectiveChildTierModel(
    val override: ChildTierModelOverride?,
    val modelSpec: ModelSpec?,
    val providerId: String,
    val providerLabel: String,
    val displayName: String,
    val contextWindowTokens: Long?,
    val effort: String,
)

/**
 * Phone-local built-in tier overrides stored as one JSON object mapping tier id (`small`, `good`,
 * `slow`) to [ChildTierModelOverride]. Missing tiers follow the Node configuration. Decoding drops
 * illegal tiers, unknown models and unsupported efforts per entry without discarding valid ones.
 */
object ChildTierModelOverrides {
    const val KEY = "builtin_tier_model_overrides_v1"

    private val serializer = MapSerializer(String.serializer(), ChildTierModelOverride.serializer())

    fun decodeOverrides(raw: String?): Map<String, ChildTierModelOverride> {
        val text = raw?.trim().orEmpty()
        if (text.isEmpty()) return emptyMap()
        val root = runCatching { NodeJson.parseToJsonElement(text).jsonObject }.getOrNull()
            ?: return emptyMap()
        val result = LinkedHashMap<String, ChildTierModelOverride>()
        for ((rawTier, element) in root) {
            val tier = ChildAgentTier.fromId(rawTier) ?: continue
            val parsed = runCatching {
                NodeJson.decodeFromString(ChildTierModelOverride.serializer(), element.toString())
            }.getOrNull() ?: continue
            val valid = validOverride(parsed) ?: continue
            result[tier.id] = valid
        }
        return result
    }

    fun encodeOverrides(overrides: Map<String, ChildTierModelOverride>): String =
        NodeJson.encodeToString(serializer, overrides)

    /** Validated entry for [tierId], or null when absent or no longer in the model catalog. */
    fun effectiveOverrideFor(
        tierId: String,
        overrides: Map<String, ChildTierModelOverride>,
    ): ChildTierModelOverride? {
        val tier = ChildAgentTier.fromId(tierId) ?: return null
        return validOverride(overrides[tier.id])
    }

    fun validOverride(override: ChildTierModelOverride?): ChildTierModelOverride? {
        if (override == null) return null
        val model = modelSpec(override) ?: return null
        val effort = override.effort.trim()
        if (effort !in model.efforts) return null
        return ChildTierModelOverride(model.modelId, effort)
    }

    fun modelSpec(override: ChildTierModelOverride?): ModelSpec? {
        if (override == null) return null
        val modelId = override.modelId.trim()
        return ModelCatalog.models.firstOrNull { it.modelId == modelId }
    }

    /** Catalog model id used as the Node default for [tierId] when the Node model is unknown locally. */
    fun tierDefaultModelId(tierId: String): String = when (ChildAgentTier.fromId(tierId)) {
        ChildAgentTier.SMALL, ChildAgentTier.GOOD -> ProviderCatalog.OPENCODE_GO_MODEL
        ChildAgentTier.SLOW -> ProviderCatalog.KIMI_MODEL
        null -> ModelCatalog.DEFAULT_MODEL_ID
    }

    /** Resolves the effective model/effort shown for a built-in tier card or detail page. */
    fun resolveEffective(
        tierId: String,
        nodeModelName: String,
        nodeModelId: String,
        nodeProvider: String,
        nodeEffort: String,
        overrides: Map<String, ChildTierModelOverride>,
    ): EffectiveChildTierModel {
        val override = effectiveOverrideFor(tierId, overrides)
        val overrideSpec = override?.let(::modelSpec)
        if (override != null && overrideSpec != null) {
            val provider = ProviderCatalog.require(overrideSpec.providerId)
            return EffectiveChildTierModel(
                override = override,
                modelSpec = overrideSpec,
                providerId = provider.id,
                providerLabel = provider.name,
                displayName = overrideSpec.name,
                contextWindowTokens = overrideSpec.contextWindowTokens,
                effort = override.effort,
            )
        }
        val fallbackSpec = ModelCatalog.find(nodeProvider, nodeModelId)
            ?: ModelCatalog.models.firstOrNull { it.modelId == nodeModelId.trim() }
        return EffectiveChildTierModel(
            override = null,
            modelSpec = fallbackSpec,
            providerId = nodeProvider.trim(),
            providerLabel = ProviderCatalog.find(nodeProvider)?.name ?: nodeProvider.trim(),
            displayName = nodeModelName,
            contextWindowTokens = fallbackSpec?.contextWindowTokens,
            effort = nodeEffort.trim(),
        )
    }

    /**
     * Model id saved with a thinking-effort change: keeps the current override model, otherwise
     * the Node model when the phone catalog knows it, otherwise the tier's default catalog model.
     */
    fun effortSelectionModelId(
        detailModelId: String,
        tierId: String,
        override: ChildTierModelOverride?,
    ): String {
        validOverride(override)?.let { return it.modelId }
        val nodeModelId = detailModelId.trim()
        if (ModelCatalog.models.any { it.modelId == nodeModelId }) return nodeModelId
        return tierDefaultModelId(tierId)
    }
}
