package app.collab.director

import app.collab.model.ChildAgentTier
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
            description = "List projects across all paired Agent Nodes. Every project carries its " +
                "nodeId and nodeName; pass nodeId to project_read or task when the same project id " +
                "exists on multiple nodes.",
            parameters = objectSchema(buildJsonObject {}, emptyList()),
        ),
        ToolSpec(
            name = "project_read",
            description = "Read one bounded directory listing or one line range of a project file through " +
                "its Agent Node. A single bounded lookup only: use it for trivial lookups of a known " +
                "directory, file and range, and for targeted verification. Use task for multi-file " +
                "or cross-module exploration. Pass nodeId when the user named a node or the project " +
                "exists on multiple nodes; otherwise the app errors node_ambiguous with candidates.",
            parameters = objectSchema(
                properties = buildJsonObject {
                    put("projectId", stringProp("Project id."))
                    put("nodeId", stringProp("Optional pairing node id; required when projectId is ambiguous."))
                    put("path", stringProp("Relative path inside the project."))
                    put("offset", integerProp("Line/entry offset, default 0."))
                    put("limit", integerProp("Line/entry limit, 1..2000, default 200."))
                },
                required = listOf("projectId"),
            ),
        ),
        ToolSpec(
            name = "agent_list",
            description = "List what each child-agent tier runs on across all paired Agent Nodes: " +
                "one entry per node and tier (small, good, slow) for the executor selected by the " +
                "user on this device (built-in agent, omp, or another executor in the node catalog), " +
                "with tier, executor, profileId, configured, provider, modelName, effort and role. " +
                "An entry with configured false and an empty profileId means that node lacks the " +
                "selected executor. Each entry carries nodeId and nodeName; a node's catalog is " +
                "fetched first when empty or stale.",
            parameters = objectSchema(buildJsonObject {}, emptyList()),
        ),
        ToolSpec(
            name = "task",
            description = "Create a child agent worker on an Agent Node for a project and tier. " +
                "Choose tier: small for quick mechanical or bounded subtasks, good for implementation " +
                "and most day-to-day work, slow for deep analysis or hard problems. Each tier runs on " +
                "the executor the user selected on this device (built-in agent, omp, or another " +
                "executor shown by agent_list). This is the " +
                "default for substantial implementation and for multi-file or cross-module " +
                "exploration, architecture analysis and broad symbol or search work. The brief must be " +
                "self-contained: objective, starting paths or symbols, constraints, read/write scope, " +
                "acceptance criteria and required evidence; exploration-only briefs forbid edits. " +
                "Pass nodeId when the user named a node or the project exists on exactly one node; " +
                "when several nodes match and none was named, the app asks the user to choose.",
            parameters = objectSchema(
                properties = buildJsonObject {
                    put("nodeId", stringProp("Optional pairing node id to select when several nodes match."))
                    put("projectId", stringProp("Project id."))
                    put(
                        "tier",
                        buildJsonObject {
                            put("type", "string")
                            put("description", "Child-agent tier: small, good, or slow.")
                            put(
                                "enum",
                                buildJsonArray {
                                    ChildAgentTier.ordered.forEach { add(JsonPrimitive(it.id)) }
                                },
                            )
                        },
                    )
                    put("brief", stringProp("Task brief (max 8000 chars)."))
                },
                required = listOf("projectId", "tier", "brief"),
            ),
        ),
        ToolSpec(
            name = "task_status",
            description = "Get the current lightweight worker summary (status, activity, usage and counts) " +
                "from whichever paired Agent Node owns workerId.",
            parameters = objectSchema(
                properties = buildJsonObject { put("workerId", stringProp("Worker id.")) },
                required = listOf("workerId"),
            ),
        ),
        ToolSpec(
            name = "task_wait",
            description = "Wait for one or more child-agent tasks to finish and return only their " +
                "WorkerSummary stats/status (never result, brief or output text). Returns immediately " +
                "for terminal tasks, waits for all requested tasks, and never cancels workers. Default " +
                "timeout ${TASK_WAIT_DEFAULT_TIMEOUT_SECONDS}s, max ${TASK_WAIT_MAX_TIMEOUT_SECONDS}s. " +
                "On timeout returns each task's current status and a timedOut flag.",
            parameters = objectSchema(
                properties = buildJsonObject {
                    put(
                        "taskIds",
                        stringArrayProp(
                            "Task ids in desired output order; duplicates are removed " +
                                "(1..$TASK_WAIT_MAX_IDS ids).",
                        ),
                    )
                    put(
                        "timeoutSeconds",
                        integerProp(
                            "Wait limit in seconds 1..$TASK_WAIT_MAX_TIMEOUT_SECONDS " +
                                "(default $TASK_WAIT_DEFAULT_TIMEOUT_SECONDS).",
                        ),
                    )
                },
                required = listOf("taskIds"),
            ),
        ),
        ToolSpec(
            name = "task_steer",
            description = "Send a steering message to a running worker on whichever paired Agent Node owns it.",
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
            description = "Abort a worker through whichever paired Agent Node owns it.",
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

private fun stringArrayProp(description: String): JsonObject = buildJsonObject {
    put("type", "array")
    put("description", description)
    put("items", buildJsonObject { put("type", "string") })
    put("minItems", 1)
    put("maxItems", TASK_WAIT_MAX_IDS)
}

internal const val TASK_WAIT_DEFAULT_TIMEOUT_SECONDS = 30
internal const val TASK_WAIT_MAX_TIMEOUT_SECONDS = 120
internal const val TASK_WAIT_MAX_IDS = 20

