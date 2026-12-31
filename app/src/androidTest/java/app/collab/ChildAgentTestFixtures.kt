package app.collab

import app.collab.model.ChildAgentExecutorIds
import app.collab.model.ChildAgentTier
import app.collab.model.NodeAgent
import app.collab.model.NodeAgentDetail
import app.collab.model.NodeAgentTool
import app.collab.model.isResolvedModelName

/** Built-in tier agent mirroring Node default efforts: small low, good high, slow max. */
fun fakeBuiltinAgent(tier: ChildAgentTier): NodeAgent = when (tier) {
    ChildAgentTier.SMALL -> NodeAgent(
        id = tier.id,
        name = "Small Worker",
        description = "Quick mechanical or tightly bounded subtasks.",
        provider = "opencode-go",
        modelAlias = "deepseek-v4.1-flash",
        modelName = "DeepSeek V4.1 Flash",
        modelId = "deepseek-v4.1-flash",
        effort = "low",
        revision = 1,
        tier = tier.id,
        executor = ChildAgentExecutorIds.BUILTIN,
        role = "",
        configured = true,
    )
    ChildAgentTier.GOOD -> NodeAgent(
        id = tier.id,
        name = "Good Worker",
        description = "Implementation and most day-to-day work.",
        provider = "opencode-go",
        modelAlias = "deepseek-v4.1-flash",
        modelName = "DeepSeek V4.1 Flash",
        modelId = "deepseek-v4.1-flash",
        effort = "high",
        revision = 1,
        tier = tier.id,
        executor = ChildAgentExecutorIds.BUILTIN,
        role = "",
        configured = true,
    )
    ChildAgentTier.SLOW -> NodeAgent(
        id = tier.id,
        name = "Slow Worker",
        description = "Deep analysis and hard problems.",
        provider = "kimi-code",
        modelAlias = "k3.1-pro",
        modelName = "Kimi K3.1 Pro",
        modelId = "k3.1-pro",
        effort = "max",
        revision = 1,
        tier = tier.id,
        executor = ChildAgentExecutorIds.BUILTIN,
        role = "",
        configured = true,
    )
}

fun fakeOmpAgent(
    tier: ChildAgentTier,
    configured: Boolean = true,
    resolved: Boolean = true,
): NodeAgent = NodeAgent(
    id = "omp-${tier.id}",
    name = when (tier) {
        ChildAgentTier.SMALL -> "omp Small"
        ChildAgentTier.GOOD -> "omp Good"
        ChildAgentTier.SLOW -> "omp Slow"
    },
    description = "Runs the ${tier.id} tier through omp.",
    provider = if (resolved) "kimi-code" else "omp",
    modelAlias = if (resolved) "k3.2-flash" else "omp",
    modelName = if (resolved) "Kimi K3.2 Flash" else "omp default",
    modelId = if (resolved) "k3.2-flash" else "",
    effort = if (resolved) "high" else "",
    revision = 1,
    tier = tier.id,
    executor = ChildAgentExecutorIds.OMP,
    role = when (tier) {
        ChildAgentTier.SMALL -> "smol"
        ChildAgentTier.GOOD -> "task"
        ChildAgentTier.SLOW -> "slow"
    },
    configured = configured,
)

/** Six-entry Node catalog ordered small(builtin), small(omp), good(...), slow(...). */
fun fakeNodeAgents(
    ompConfigured: Boolean = true,
    ompResolved: Boolean = true,
): List<NodeAgent> =
    ChildAgentTier.ordered.flatMap { tier ->
        listOf(fakeBuiltinAgent(tier), fakeOmpAgent(tier, ompConfigured, ompResolved))
    }

fun fakeAgentDetail(agent: NodeAgent): NodeAgentDetail {
    val omp = ChildAgentExecutorIds.resolve(agent.executor, agent.id) == ChildAgentExecutorIds.OMP
    return NodeAgentDetail(
        id = agent.id,
        name = agent.name,
        description = agent.description,
        provider = agent.provider,
        modelAlias = agent.modelAlias,
        modelName = agent.modelName,
        modelId = agent.modelId,
        effort = agent.effort,
        revision = agent.revision,
        tier = agent.tier,
        executor = agent.executor,
        role = agent.role,
        configured = agent.configured,
        contextWindow = when {
            !omp -> 1_000_000
            isResolvedModelName(agent.modelName) -> 1_048_576
            else -> 0
        },
        prompt = if (omp) "" else "Built-in read-only child agent prompt.",
        tools = if (omp) {
            emptyList()
        } else {
            listOf(
                NodeAgentTool("read", "Read a file"),
                NodeAgentTool("bash", "Run a command"),
            )
        },
    )
}

fun fakeAgentDetails(
    ompConfigured: Boolean = true,
    ompResolved: Boolean = true,
): Map<String, NodeAgentDetail> =
    fakeNodeAgents(ompConfigured, ompResolved).associate { it.id to fakeAgentDetail(it) }

/** Fake third executor catalog entry (`claude`) with its own profile id `claude-<tier>`. */
fun fakeClaudeAgent(tier: ChildAgentTier, configured: Boolean = true): NodeAgent = NodeAgent(
    id = "claude-${tier.id}",
    name = "claude ${tier.id}",
    description = "Runs the ${tier.id} tier through claude.",
    provider = "claude",
    modelAlias = "claude",
    modelName = "Claude Sonnet",
    modelId = "claude-sonnet",
    effort = "medium",
    revision = 1,
    tier = tier.id,
    executor = "claude",
    role = "",
    configured = configured,
)
