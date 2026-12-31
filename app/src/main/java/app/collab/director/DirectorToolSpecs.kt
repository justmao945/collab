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
        ToolSpec(
            name = "task_list",
            description = "List worker summaries across all paired Agent Nodes, optionally filtered " +
                "by projectId and/or status (queued, running, idle, failed, interrupted, cancelled). " +
                "Returns stats/status only, never brief or output.",
            parameters = objectSchema(
                properties = buildJsonObject {
                    put("projectId", stringProp("Optional project id filter."))
                    put("status", stringProp("Optional exact worker status filter."))
                    put("limit", integerProp("Maximum results 1..100, default 20."))
                },
                required = emptyList(),
            ),
        ),
        ToolSpec(
            name = "project_grep",
            description = "Search file contents inside one project on its Agent Node. Read-only, " +
                "bounded results with path, line, column and preview; pass nodeId when the project " +
                "exists on multiple nodes.",
            parameters = objectSchema(
                properties = buildJsonObject {
                    put("projectId", stringProp("Project id."))
                    put("nodeId", stringProp("Optional pairing node id; required when projectId is ambiguous."))
                    put("query", stringProp("Text or regex query (max 512 chars)."))
                    put("glob", stringProp("Optional path glob filter."))
                    put("maxResults", integerProp("Maximum matches 1..200, default 50."))
                },
                required = listOf("projectId", "query"),
            ),
        ),
        ToolSpec(
            name = "project_glob",
            description = "List file paths matching a glob inside one project on its Agent Node. " +
                "Read-only and bounded; pass nodeId when the project exists on multiple nodes.",
            parameters = objectSchema(
                properties = buildJsonObject {
                    put("projectId", stringProp("Project id."))
                    put("nodeId", stringProp("Optional pairing node id; required when projectId is ambiguous."))
                    put("pattern", stringProp("Glob pattern (max 512 chars)."))
                    put("maxResults", integerProp("Maximum matches 1..200, default 50."))
                },
                required = listOf("projectId", "pattern"),
            ),
        ),
        ToolSpec(
            name = "memory_write",
            description = "Save one durable project fact, decision or user preference (max 1 KiB). " +
                "Pass projectId for project scope; omit for global. Never store secrets.",
            parameters = objectSchema(
                properties = buildJsonObject {
                    put("key", stringProp("Memory key (max 128 chars)."))
                    put("value", stringProp("Memory value (max 1024 chars)."))
                    put("projectId", stringProp("Optional project id for project-scoped memory."))
                },
                required = listOf("key", "value"),
            ),
        ),
        ToolSpec(
            name = "memory_list",
            description = "List saved global memories and, when projectId is given, that project's memories.",
            parameters = objectSchema(
                properties = buildJsonObject {
                    put("projectId", stringProp("Optional project id."))
                },
                required = emptyList(),
            ),
        ),
        ToolSpec(
            name = "memory_forget",
            description = "Delete one saved memory entry by key, from global (no projectId) or a project scope.",
            parameters = objectSchema(
                properties = buildJsonObject {
                    put("key", stringProp("Memory key."))
                    put("projectId", stringProp("Optional project id."))
                },
                required = listOf("key"),
            ),
        ),
        ToolSpec(
            name = "schedule_add",
            description = "Create a scheduled prompt that runs this conversation later. kind is " +
                "'interval' (everyMinutes >= 15) or 'daily' (localTime HH:MM, device local time). " +
                "The user confirms before it is created.",
            parameters = objectSchema(
                properties = buildJsonObject {
                    put("name", stringProp("Short schedule name (max 100 chars)."))
                    put("prompt", stringProp("Prompt sent on each run (max 4000 chars)."))
                    put(
                        "kind",
                        buildJsonObject {
                            put("type", "string")
                            put("description", "interval or daily.")
                            put(
                                "enum",
                                buildJsonArray {
                                    add(JsonPrimitive("interval"))
                                    add(JsonPrimitive("daily"))
                                },
                            )
                        },
                    )
                    put("everyMinutes", integerProp("Interval in minutes, >= 15 (interval kind)."))
                    put("localTime", stringProp("Local time HH:MM (daily kind)."))
                    put("projectId", stringProp("Optional default project id."))
                    put(
                        "tier",
                        buildJsonObject {
                            put("type", "string")
                            put("description", "Child-agent tier for the scheduled prompt: small, good, or slow.")
                            put(
                                "enum",
                                buildJsonArray {
                                    ChildAgentTier.ordered.forEach { add(JsonPrimitive(it.id)) }
                                },
                            )
                        },
                    )
                },
                required = listOf("name", "prompt", "kind"),
            ),
        ),
        ToolSpec(
            name = "schedule_list",
            description = "List all scheduled prompts with their cadence, next run time and last status.",
            parameters = objectSchema(buildJsonObject {}, emptyList()),
        ),
        ToolSpec(
            name = "schedule_cancel",
            description = "Delete one scheduled prompt by id.",
            parameters = objectSchema(
                properties = buildJsonObject { put("id", stringProp("Schedule id.")) },
                required = listOf("id"),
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

