package app.collab.ui

import app.collab.director.directorToolSpecs
import app.collab.model.ToolSpec
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

/** Builds the Chat tools disclosure directly from the live Director tool registry. */
internal fun agentContextTools(): List<AgentContextTool> =
    directorToolSpecs().map(::agentContextTool)

internal fun agentContextTool(spec: ToolSpec): AgentContextTool {
    val properties = spec.parameters["properties"] as? JsonObject ?: JsonObject(emptyMap())
    val required = (spec.parameters["required"] as? JsonArray)
        ?.mapNotNull { (it as? JsonPrimitive)?.content }
        ?.toSet()
        .orEmpty()
    var actions: List<String> = emptyList()
    val params = ArrayList<ToolParam>()
    for ((name, value) in properties) {
        val schema = value as? JsonObject ?: continue
        val enumValues = (schema["enum"] as? JsonArray)
            ?.mapNotNull { (it as? JsonPrimitive)?.content }
        if (name == "action") {
            actions = enumValues.orEmpty()
            continue
        }
        params += ToolParam(
            name = name,
            type = (schema["type"] as? JsonPrimitive)?.content.orEmpty(),
            description = (schema["description"] as? JsonPrimitive)?.content.orEmpty(),
            required = name in required,
            enum = enumValues,
        )
    }
    return AgentContextTool(
        name = spec.name,
        summary = spec.description.substringBefore(". ").trim(),
        actions = actions,
        params = params,
    )
}
