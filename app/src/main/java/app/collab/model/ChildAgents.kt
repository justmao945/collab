package app.collab.model

import androidx.annotation.StringRes
import androidx.compose.runtime.Composable
import androidx.compose.ui.res.stringResource
import app.collab.R
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/** Child-agent tier in fixed runtime order: small, good, slow. */
enum class ChildAgentTier(
    val id: String,
    val order: Int,
    @StringRes val labelRes: Int,
    @StringRes val subtitleRes: Int,
) {
    SMALL(
        id = "small",
        order = 0,
        labelRes = R.string.child_agent_tier_small,
        subtitleRes = R.string.child_agent_tier_small_subtitle,
    ),
    GOOD(
        id = "good",
        order = 1,
        labelRes = R.string.child_agent_tier_good,
        subtitleRes = R.string.child_agent_tier_good_subtitle,
    ),
    SLOW(
        id = "slow",
        order = 2,
        labelRes = R.string.child_agent_tier_slow,
        subtitleRes = R.string.child_agent_tier_slow_subtitle,
    );

    @Composable
    fun label(): String = stringResource(labelRes)

    @Composable
    fun subtitle(): String = stringResource(subtitleRes)

    companion object {
        val ordered: List<ChildAgentTier> = entries.sortedBy { it.order }

        fun fromId(raw: String?): ChildAgentTier? = ordered.firstOrNull { it.id == raw?.trim() }

        /** Lenient lookup for decoded DTOs and legacy catalogs whose tier field is empty. */
        fun resolve(tier: String?, agentId: String?): ChildAgentTier? = fromId(tier)
            ?: ordered.firstOrNull { candidate ->
                val id = agentId?.trim().orEmpty()
                id == candidate.id || id == "omp-${candidate.id}"
            }
    }
}

/** Open executor id from a Node catalog row: known ids are builtin/omp, future ids are valid. */
typealias ChildAgentExecutorId = String

/** Known executor ids and lenient resolution; unknown catalog ids are preserved as-is. */
object ChildAgentExecutorIds {
    const val BUILTIN: ChildAgentExecutorId = "builtin"
    const val OMP: ChildAgentExecutorId = "omp"

    val known: List<ChildAgentExecutorId> = listOf(BUILTIN, OMP)

    /**
     * Non-blank executor ids are kept as-is; missing/blank ids fall back to builtin, and legacy
     * catalogs without an executor field infer omp from an `omp-*` profile id.
     */
    fun resolve(raw: String?, agentId: String? = null): ChildAgentExecutorId {
        val executor = raw?.trim().orEmpty()
        if (executor.isNotEmpty()) return executor
        return if (agentId?.trim()?.startsWith("omp-") == true) OMP else BUILTIN
    }
}

/** Localized executor labels for known ids; unknown executor ids render as their raw id. */
object ChildAgentExecutorLabels {
    @Composable
    fun title(executorId: ChildAgentExecutorId): String = when (executorId) {
        ChildAgentExecutorIds.BUILTIN -> stringResource(R.string.child_agent_executor_builtin_title)
        ChildAgentExecutorIds.OMP -> stringResource(R.string.child_agent_executor_omp_title)
        else -> executorId
    }
}

/**
 * Phone-local executor preference: one executor id stored as a plain or JSON string under
 * [KEY]. When [KEY] is absent, the legacy per-tier map [LEGACY_KEY] is read for its small-tier
 * value; the legacy row is left untouched. Missing, blank or malformed values fall back to
 * builtin, and any other non-blank executor id (including future executors) is kept as stored.
 */
object ChildAgentExecutorPrefs {
    const val KEY = "child_agent_executor"
    const val LEGACY_KEY = "child_agent_executors"

    fun default(): ChildAgentExecutorId = ChildAgentExecutorIds.BUILTIN

    fun executor(raw: ChildAgentExecutorId?): ChildAgentExecutorId =
        raw?.trim()?.takeIf { it.isNotEmpty() } ?: default()

    fun encode(executor: ChildAgentExecutorId): String = executor(executor)

    fun decode(raw: String?): ChildAgentExecutorId {
        val text = raw?.trim().orEmpty()
        if (text.isEmpty()) return default()
        if (text.startsWith("{") || text.startsWith("[") || text.startsWith("\"")) {
            val parsed = runCatching { Json.parseToJsonElement(text) }.getOrNull()
            val content = (parsed as? JsonPrimitive)?.takeIf { it.isString }?.content
            return executor(content)
        }
        if (text.any { it.isWhitespace() }) return default()
        return executor(text)
    }

    fun decode(current: String?, legacy: String?): ChildAgentExecutorId {
        if (current != null) return decode(current)
        return legacySmall(legacy)
    }

    private fun legacySmall(raw: String?): ChildAgentExecutorId {
        if (raw.isNullOrBlank()) return default()
        val parsed = runCatching { Json.parseToJsonElement(raw) as? JsonObject }.getOrNull()
            ?: return default()
        val value = (parsed[ChildAgentTier.SMALL.id] as? JsonPrimitive)
            ?.takeIf { it.isString }
            ?.content
        return executor(value)
    }
}

/** All rows on paired nodes for one tier on one executor id, preserving node order. */
fun List<NodeAgentItem>.agentsFor(
    tier: ChildAgentTier,
    executor: ChildAgentExecutorId,
): List<NodeAgentItem> = filter { item ->
    ChildAgentTier.resolve(item.agent.tier, item.id) == tier &&
        ChildAgentExecutorIds.resolve(item.agent.executor, item.id) == executor
}

/** Distinct executor ids present across paired nodes: builtin, omp, then other first-seen ids. */
fun List<NodeAgentItem>.catalogExecutors(): List<ChildAgentExecutorId> {
    val present = map { ChildAgentExecutorIds.resolve(it.agent.executor, it.id) }.distinct()
    val known = ChildAgentExecutorIds.known.filter { it in present }
    return known + present.filterNot { it in known }
}

/** Distinct non-blank model names across tiers for [executor], in fixed tier order. */
fun List<NodeAgentItem>.distinctModelNames(executor: ChildAgentExecutorId): List<String> =
    ChildAgentTier.ordered
        .flatMap { tier -> agentsFor(tier, executor) }
        .map { item -> item.modelName.ifBlank { item.modelAlias }.trim() }
        .filter { it.isNotEmpty() }
        .distinct()

/** True when the Node reported a real model name rather than omp's default placeholder. */
fun isResolvedModelName(name: String): Boolean {
    val trimmed = name.trim()
    return trimmed.isNotEmpty() && trimmed != "omp default" && trimmed != "默认"
}

/** Distinct resolved modelName values across tiers for [executor], in fixed tier order. */
fun List<NodeAgentItem>.distinctResolvedModelNames(
    executor: ChildAgentExecutorId,
): List<String> = ChildAgentTier.ordered
    .flatMap { tier -> agentsFor(tier, executor) }
    .map { item -> item.modelName.trim() }
    .filter(::isResolvedModelName)
    .distinct()

/** Distinct non-blank roles across tiers for [executor], in fixed tier order. */
fun List<NodeAgentItem>.distinctRoles(executor: ChildAgentExecutorId): List<String> =
    ChildAgentTier.ordered
        .flatMap { tier -> agentsFor(tier, executor) }
        .map { item -> item.role.trim() }
        .filter { it.isNotEmpty() }
        .distinct()

/** Distinct executor ids present for one tier across paired nodes, in catalog order. */
fun List<NodeAgentItem>.executorsFor(tier: ChildAgentTier): List<ChildAgentExecutorId> =
    filter { ChildAgentTier.resolve(it.agent.tier, it.id) == tier }
        .map { ChildAgentExecutorIds.resolve(it.agent.executor, it.id) }
        .distinct()

/** The catalog row matching one (tier, executor) pair, or null when this node lacks it. */
fun List<NodeAgent>.agentFor(
    tier: ChildAgentTier,
    executor: ChildAgentExecutorId,
): NodeAgent? = firstOrNull { agent ->
    ChildAgentTier.resolve(agent.tier, agent.id) == tier &&
        ChildAgentExecutorIds.resolve(agent.executor, agent.id) == executor
}

/** Groups rows into the fixed tier order for one executor id. */
fun groupChildAgentsByTier(
    items: List<NodeAgentItem>,
    executor: ChildAgentExecutorId,
): Map<ChildAgentTier, List<NodeAgentItem>> =
    ChildAgentTier.ordered.associateWith { items.agentsFor(it, executor) }
