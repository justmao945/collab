package app.collab.director

import app.collab.model.ToolSpec
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/** Tool allowlist specs and JSON-schema helpers kept separate from tool execution. */
internal fun directorToolSpecs(): List<ToolSpec> = listOf(
        ToolSpec(
            name = "todo",
            description = "Read or update the single global persistent Director to-do list.",
            parameters = objectSchema(
                properties = buildJsonObject {
                    put("action", stringProp("One of list, add, update, delete."))
                    put("id", stringProp("To-do id for update/delete."))
                    put("text", stringProp("To-do text for add/update."))
                    put("done", booleanProp("Completion flag for update."))
                },
                required = listOf("action"),
            ),
        ),
        ToolSpec(
            name = "web_search",
            description = "Search the web through the selected model provider (Kimi Code " +
                "search, or keyless public search on OpenCode Go).",
            parameters = objectSchema(
                properties = buildJsonObject {
                    put("query", stringProp("Search query (max 512 chars)."))
                    put("count", integerProp("Result count 1..6, default 5."))
                    put("need_content", booleanProp("Fetch page content context instead of links only; default false."))
                },
                required = listOf("query"),
            ),
        ),
        ToolSpec(
            name = "fetch",
            description = "Fetch a web page as readable Markdown/text through the selected model " +
                "provider (Kimi Code fetch, or direct readable fetch on OpenCode Go).",
            parameters = objectSchema(
                properties = buildJsonObject {
                    put("url", stringProp("http(s) URL to fetch (max 2048 chars)."))
                },
                required = listOf("url"),
            ),
        ),
        ToolSpec(
            name = "project_list",
            description = "List projects available on the paired Agent Node.",
            parameters = objectSchema(buildJsonObject {}, emptyList()),
        ),
        ToolSpec(
            name = "project_read",
            description = "Read one bounded directory listing or one line range of a project file through " +
                "the paired Agent Node. A single bounded lookup only: use it for trivial lookups of a known " +
                "directory, file and range, and for targeted verification. Use delegate_task for multi-file " +
                "or cross-module exploration.",
            parameters = objectSchema(
                properties = buildJsonObject {
                    put("projectId", stringProp("Project id."))
                    put("path", stringProp("Relative path inside the project."))
                    put("offset", integerProp("Line/entry offset, default 0."))
                    put("limit", integerProp("Line/entry limit, 1..2000, default 200."))
                },
                required = listOf("projectId"),
            ),
        ),
        ToolSpec(
            name = "worker_profile_list",
            description = "List built-in child agent profiles available on the paired Agent Node.",
            parameters = objectSchema(buildJsonObject {}, emptyList()),
        ),
        ToolSpec(
            name = "delegate_task",
            description = "Create a child agent worker on the paired Agent Node for a project and profile. " +
                "This is the default for substantial implementation and for multi-file or cross-module " +
                "exploration, architecture analysis and broad symbol or search work. The brief must be " +
                "self-contained: objective, starting paths or symbols, constraints, read/write scope, " +
                "acceptance criteria and required evidence; exploration-only briefs forbid edits.",
            parameters = objectSchema(
                properties = buildJsonObject {
                    put("projectId", stringProp("Project id."))
                    put("profileId", stringProp("Built-in agent profile id."))
                    put("brief", stringProp("Task brief (max 8000 chars)."))
                },
                required = listOf("projectId", "profileId", "brief"),
            ),
        ),
        ToolSpec(
            name = "task_status",
            description = "Get the current lightweight worker summary (status, activity, usage and counts).",
            parameters = objectSchema(
                properties = buildJsonObject { put("workerId", stringProp("Worker id.")) },
                required = listOf("workerId"),
            ),
        ),
        ToolSpec(
            name = "task_steer",
            description = "Send a steering message to a running worker (native Agent Node steer).",
            parameters = objectSchema(
                properties = buildJsonObject {
                    put("workerId", stringProp("Worker id."))
                    put("message", stringProp("Steer message (max 8000 chars)."))
                },
                required = listOf("workerId", "message"),
            ),
        ),
        ToolSpec(
            name = "task_cancel",
            description = "Abort a worker through the paired Agent Node.",
            parameters = objectSchema(
                properties = buildJsonObject { put("workerId", stringProp("Worker id.")) },
                required = listOf("workerId"),
            ),
        ),
    )


private fun objectSchema(properties: JsonObject, required: List<String>): JsonObject =
        buildJsonObject {
            put("type", "object")
            put("properties", properties)
            put("required", buildJsonArray { required.forEach { add(JsonPrimitive(it)) } })
            put("additionalProperties", false)
        }

private fun stringProp(description: String): JsonObject = buildJsonObject {
        put("type", "string")
        put("description", description)
    }

private fun integerProp(description: String): JsonObject = buildJsonObject {
        put("type", "integer")
        put("description", description)
    }

private fun booleanProp(description: String): JsonObject = buildJsonObject {
        put("type", "boolean")
        put("description", description)
    }

