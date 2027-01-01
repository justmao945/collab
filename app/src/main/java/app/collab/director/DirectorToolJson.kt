package app.collab.director

import app.collab.db.TodoEntity
import app.collab.model.ChildAgentExecutorId
import app.collab.model.ChildAgentTier
import app.collab.model.ChildTierModelOverride
import app.collab.model.ChildTierModelOverrides
import app.collab.model.NodeAgent
import app.collab.model.PairedNode
import app.collab.model.ProjectInfo
import app.collab.model.WorkerSummary
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

internal fun todoJson(todo: TodoEntity): JsonObject = buildJsonObject {
    put("id", todo.id)
    put("text", todo.text)
    put("done", todo.done)
    put("createdAt", todo.createdAt)
    put("updatedAt", todo.updatedAt)
}

internal fun projectJson(node: PairedNode, project: ProjectInfo): JsonObject = buildJsonObject {
    put("nodeId", node.nodeId)
    put("nodeName", node.nodeName)
    put("id", project.id)
    put("name", project.name)
    put("root", project.root)
    put("activeWorkers", project.activeWorkers)
}

/** One entry per (node, tier) for the executor currently selected by the user. */
internal fun tierAgentJson(
    node: PairedNode,
    tier: ChildAgentTier,
    executor: ChildAgentExecutorId,
    profileId: String,
    agent: NodeAgent?,
    modelOverride: ChildTierModelOverride? = null,
): JsonObject = buildJsonObject {
    val override = ChildTierModelOverrides.validOverride(modelOverride)
    val overrideSpec = ChildTierModelOverrides.modelSpec(override)
    put("nodeId", node.nodeId)
    put("nodeName", node.nodeName)
    put("tier", tier.id)
    put("executor", executor)
    put("profileId", profileId)
    put("profileName", agent?.name?.takeIf { it.isNotBlank() } ?: profileId)
    put("configured", agent?.configured ?: false)
    put("provider", overrideSpec?.providerId ?: agent?.provider.orEmpty())
    put("modelName", if (overrideSpec != null && override != null) overrideSpec.name else agent?.modelName.orEmpty())
    put("effort", if (override != null) override.effort else agent?.effort.orEmpty())
    put("role", agent?.role.orEmpty())
}

internal fun workerJson(worker: WorkerSummary, json: Json): String =
    json.encodeToString(WorkerSummary.serializer(), worker)

internal fun toolErrorJson(
    code: String,
    message: String,
    candidates: List<JsonObject>? = null,
    available: List<JsonObject>? = null,
): String = buildJsonObject {
    put(
        "error",
        buildJsonObject {
            put("code", code)
            put("message", message.take(600))
            if (candidates != null) put("candidates", JsonArray(candidates))
            if (available != null) put("available", JsonArray(available))
        },
    )
}.toString()

internal fun capToolResult(raw: String): String {
    if (raw.length <= DirectorTools.MAX_TOOL_RESULT_CHARS) return raw
    return buildJsonObject {
        put("truncated", true)
        put("originalLength", raw.length)
        put("content", raw.take(DirectorTools.MAX_TOOL_RESULT_CHARS))
    }.toString()
}
