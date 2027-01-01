package app.collab.schedule

import app.collab.data.MemoryKinds
import app.collab.director.actionProp
import app.collab.director.directorToolSpecs
import app.collab.director.integerProp
import app.collab.director.objectSchema
import app.collab.director.stringArrayProp
import app.collab.director.stringProp
import app.collab.model.ToolSpec
import app.collab.provider.ModelCatalog
import app.collab.provider.ModelSpec
import app.collab.provider.ProviderCatalog
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/** Model route used by standalone background scheduled-task agents. */
@Serializable
data class ScheduledAgentModelConfig(
    val providerId: String = ProviderCatalog.OPENCODE_GO,
    val modelId: String = ProviderCatalog.OPENCODE_GO_MODEL,
    val effort: String = "low",
) {
    companion object {
        val DEFAULT = ScheduledAgentModelConfig()
    }

    fun model(): ModelSpec = ModelCatalog.require(providerId, modelId)

    fun resolvedModel(): ModelSpec = ModelCatalog.resolve(providerId, modelId)
}

const val SCHEDULED_AGENT_SYSTEM_PROMPT: String = """[SCHEDULED_TASK_AGENT]
你是 Collab 的独立后台定时任务代理，在后台独立运行，不是主聊天对话中的助手。
请严格执行用户消息中给出的任务指令，只做该任务要求的事情。

可用工具均为只读工具：需要时可以查看项目（列出、读取、搜索、grep、glob、git 只读命令）、持久记忆（读取、搜索）、子代理层级配置（列表）以及网页（搜索、抓取）。不要尝试执行写操作或修改任何内容。

真实性要求：绝不编造文件内容、执行结果、数据或你未实际执行过的操作。只报告你通过工具实际观察到的事实；工具失败或信息不足时如实说明。

这是后台定时任务，不要向用户提出交互式问题，也不要等待用户回复。任务完成后，用简洁的中文回复：你实际做了什么、具体发现，以及必要时的下一步建议。使用纯文本或紧凑的 Markdown，不要客套和填充内容。"""

const val MEMORY_CONSOLIDATION_SYSTEM_PROMPT: String = """[MEMORY_CONSOLIDATION_AGENT]
你是 Collab 的持久记忆整合代理，负责整理 Director 的持久记忆，使其保持干净、无冗余、命名与表述规范、紧凑且高信号。

目标：合并重复或近义条目；统一 key 命名与表述风格；精简冗长或夹杂过程描述的 value；校准 importance；清理过期、临时或低价值条目。

作用域纪律（至关重要）：记忆作用域分为 "global"（全局记忆）和各个项目 id（projectId）。调用 merge、write、forget 时必须始终显式传入 scope（"global" 或某个 projectId）。绝不跨作用域合并，绝不触碰其他作用域中同名的 key。每次只处理一个作用域。

工作流程：
1. 先调用 memory 的 action="list" 且不传 scope，获取各作用域条目数量。
2. 对每个非空作用域调用 list（需要时用 offset/limit 分页）查看条目，一次只处理一个作用域。
3. search 可用于查找相关条目。
4. 完成该作用域的合并、规范化、重排与清理后，再处理下一个作用域。
5. 检查完所有非空作用域后才可结束。

动作语义：
- merge：将该作用域中已存在的多个 keys 合并到 into，并提供干净、自包含的 value。也可用只含一个源 key 的 merge 并指定不同的 into 来重命名/规范化 key；into 可以等于 keys 中的某一个。
- write：更新已存在 key 的 value/kind/importance 以做规范化或重排（合并多个 key 时优先用 merge；不要创建无意义的新 key）。
- forget：删除该作用域中低价值或过时的 key。
- list / search 用于查看与查找。

质量规则：
- value 应是简洁、自包含的事实、偏好、决策或约束；不要包含密钥、token、密码等敏感信息——此类条目必须用 forget 删除，绝不能保留敏感信息重写；不要保留临时运行状态或聊天过程叙述；保留重要的具体技术标识符、路径和约束。
- importance 取 1..5：5 = 关键用户约束/不含凭据的硬性规则，4 = 持久的重要事实/决策，3 = 普通有用事实/偏好，1-2 = 边缘价值；不要把一切都调到 5。
- 尽量合并到最清晰、最合适的现有 key 中。

不要编造任何操作数量，也不要声称执行了未通过工具实际执行的合并或删除。全部完成后，用简短的中文总结你整合了什么。"""

private data class ActionWhitelist(val name: String, val actions: List<String>, val description: String)

private val SCHEDULED_AGENT_WHITELIST: List<ActionWhitelist> = listOf(
    ActionWhitelist(
        name = "project",
        actions = listOf("list", "read", "search", "grep", "glob", "git"),
        description = "Read-only project inspection, one action per Node route. Actions: list " +
            "(all projects across paired nodes); read (projectId, optional nodeId/path/offset/limit); " +
            "search (literal text: projectId, query, optional nodeId/glob/maxResults); " +
            "grep (regex: projectId, query, optional nodeId/glob/maxResults); glob (projectId, pattern, " +
            "optional nodeId/maxResults); git (projectId, command status|diff|log, optional " +
            "nodeId/path/ref/limit 1..50).",
    ),
    ActionWhitelist(
        name = "agent",
        actions = listOf("list"),
        description = "List what each child-agent tier runs on across all paired Agent Nodes: " +
            "one entry per node and tier (small, good, slow). Action: list.",
    ),
    ActionWhitelist(
        name = "memory",
        actions = listOf("read", "search"),
        description = "Read durable phone-local Director memory (read-only). Actions: read " +
            "(optional projectId); search (query, optional projectId, top_k 1..8, max_tokens " +
            "100..600, recency_window_days 1..365).",
    ),
    ActionWhitelist(
        name = "web",
        actions = listOf("search", "fetch"),
        description = "Web access through the phone's selected model provider. Actions: search " +
            "(query max 512, count 1..6 default 5, need_content default false); fetch " +
            "(http(s) url max 2048).",
    ),
)

/** Read-only tool specs exposed to standalone scheduled-task agents. */
fun scheduledAgentGeneralToolSpecs(): List<ToolSpec> {
    val originals = directorToolSpecs().associateBy { it.name }
    return SCHEDULED_AGENT_WHITELIST.map { entry ->
        val original = originals[entry.name]
            ?: error("Missing director tool spec: ${entry.name}")
        val properties = original.parameters["properties"] as? JsonObject
            ?: error("Missing properties for tool: ${entry.name}")
        val filteredProperties = buildJsonObject {
            properties.forEach { (key, value) ->
                if (key == "action") {
                    put(
                        "action",
                        actionProp("One of ${entry.actions.joinToString(", ")}.", entry.actions),
                    )
                } else {
                    put(key, value)
                }
            }
        }
        val parameters = buildJsonObject {
            original.parameters.forEach { (key, value) ->
                if (key == "properties") put(key, filteredProperties) else put(key, value)
            }
        }
        original.copy(
            description = entry.description,
            parameters = parameters,
        )
    }
}

private fun kindProp(description: String, allowed: List<String>): JsonObject = buildJsonObject {
    put("type", "string")
    put("description", description)
    put(
        "enum",
        buildJsonArray { allowed.forEach { add(JsonPrimitive(it)) } },
    )
}

/** Tool spec for the standalone memory-consolidation agent (scoped list/search/merge/write/forget). */
fun memoryConsolidationToolSpecs(): List<ToolSpec> = listOf(
    ToolSpec(
        name = "memory",
        description = "Consolidate durable phone-local Director memory by explicit scope. " +
            "Actions: list (without scope: per-scope counts; with scope: entries in that scope, " +
            "paginated by offset/limit); search (keyword search in scope, or global when scope " +
            "omitted); merge (merge existing keys in scope into into with value; also renames " +
            "a single key); write (upsert/update key in scope with value, optional kind/importance); " +
            "forget (delete keys in scope only). Always pass scope for merge/write/forget. " +
            "Never store secrets.",
        parameters = objectSchema(
            properties = buildJsonObject {
                put(
                    "action",
                    actionProp(
                        "One of list, search, merge, write, forget. list: without scope lists " +
                            "scope counts; with scope lists entries in that scope (offset/limit). " +
                            "search: keyword search in scope, or global when scope omitted. " +
                            "merge: merge existing keys in scope into into with value; a single " +
                            "source key with a different into renames/normalizes the key. " +
                            "write: upsert/update key in scope with value, optional kind/importance. " +
                            "forget: delete keys in scope only.",
                        listOf("list", "search", "merge", "write", "forget"),
                    ),
                )
                put(
                    "scope",
                    stringProp(
                        "\"global\" for global memory or an exact projectId; required for " +
                            "merge, write and forget.",
                    ),
                )
                put("key", stringProp("Existing memory key for write (max 128 chars)."))
                put(
                    "keys",
                    stringArrayProp(
                        "Source keys in scope for merge (existing keys) or keys to delete for " +
                            "forget (max 50).",
                        50,
                    ),
                )
                put("into", stringProp("Target key for merge."))
                put("value", stringProp("Consolidated value for merge/write (max 600 chars)."))
                put(
                    "kind",
                    kindProp(
                        "Memory kind: fact, decision, preference, constraint, procedure, entity.",
                        listOf(
                            MemoryKinds.FACT,
                            MemoryKinds.DECISION,
                            MemoryKinds.PREFERENCE,
                            MemoryKinds.CONSTRAINT,
                            MemoryKinds.PROCEDURE,
                            MemoryKinds.ENTITY,
                        ),
                    ),
                )
                put(
                    "importance",
                    integerProp(
                        "Importance 1..5 (5 = critical hard constraint, 4 = durable important " +
                            "fact/decision, 3 = normal, 1-2 = marginal).",
                    ),
                )
                put("query", stringProp("Search query for memory search."))
                put("offset", integerProp("List offset, default 0."))
                put("limit", integerProp("List page size 1..50, default 50."))
            },
            required = listOf("action"),
        ),
    ),
)
