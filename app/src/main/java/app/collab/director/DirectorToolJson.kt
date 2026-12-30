package app.collab.director

import app.collab.db.TodoEntity
import app.collab.model.NodeAgent
import app.collab.model.PairedNode
import app.collab.model.ProjectInfo
import app.collab.model.WorkerSummary
import kotlinx.serialization.KSerializer
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.encodeToJsonElement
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

internal fun agentJson(agent: NodeAgent, json: Json): JsonObject {
    @Suppress("UNCHECKED_CAST")
    val serializer = NodeAgent.serializer() as KSerializer<NodeAgent>
    return json.encodeToJsonElement(serializer, agent) as JsonObject
}

internal fun agentWithNodeJson(node: PairedNode, agent: NodeAgent, json: Json): JsonObject =
    buildJsonObject {
        put("nodeId", node.nodeId)
        put("nodeName", node.nodeName)
        agentJson(agent, json).forEach { (key, value) -> put(key, value) }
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
