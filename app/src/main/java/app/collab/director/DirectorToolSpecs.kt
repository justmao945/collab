package app.collab.director

import app.collab.model.ChildAgentTier
import app.collab.model.ToolSpec
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

internal const val TASK_WAIT_DEFAULT_TIMEOUT_SECONDS = 30
internal const val TASK_WAIT_MAX_TIMEOUT_SECONDS = 120
internal const val TASK_WAIT_MAX_IDS = 20

internal const val TASK_ACTION_START = "start"
internal const val TASK_ACTION_LIST = "list"
internal const val TASK_ACTION_STATUS = "status"
internal const val TASK_ACTION_STEER = "steer"
internal const val TASK_ACTION_CANCEL = "cancel"
internal const val TASK_ACTION_WAIT = "wait"
internal val TASK_ACTIONS = listOf(
    TASK_ACTION_START, TASK_ACTION_LIST, TASK_ACTION_STATUS,
    TASK_ACTION_STEER, TASK_ACTION_CANCEL, TASK_ACTION_WAIT,
)

internal const val PROJECT_ACTION_LIST = "list"
internal const val PROJECT_ACTION_READ = "read"
internal const val PROJECT_ACTION_SEARCH = "search"
internal const val PROJECT_ACTION_GREP = "grep"
internal const val PROJECT_ACTION_GLOB = "glob"
internal const val PROJECT_ACTION_GIT = "git"
internal val PROJECT_ACTIONS = listOf(
    PROJECT_ACTION_LIST, PROJECT_ACTION_READ, PROJECT_ACTION_SEARCH,
    PROJECT_ACTION_GREP, PROJECT_ACTION_GLOB, PROJECT_ACTION_GIT,
)

internal const val MEMORY_ACTION_WRITE = "write"
internal const val MEMORY_ACTION_READ = "read"
internal const val MEMORY_ACTION_FORGET = "forget"
internal const val MEMORY_ACTION_SEARCH = "search"
internal const val MEMORY_ACTION_CONSOLIDATE = "consolidate"
internal val MEMORY_ACTIONS = listOf(
    MEMORY_ACTION_WRITE, MEMORY_ACTION_READ, MEMORY_ACTION_FORGET, MEMORY_ACTION_SEARCH,
    MEMORY_ACTION_CONSOLIDATE,
)

internal const val SCHEDULE_ACTION_ADD = "add"
internal const val SCHEDULE_ACTION_LIST = "list"
internal const val SCHEDULE_ACTION_GET = "get"
internal const val SCHEDULE_ACTION_UPDATE = "update"
internal const val SCHEDULE_ACTION_CANCEL = "cancel"
internal val SCHEDULE_ACTIONS = listOf(
    SCHEDULE_ACTION_ADD, SCHEDULE_ACTION_LIST, SCHEDULE_ACTION_GET,
    SCHEDULE_ACTION_UPDATE, SCHEDULE_ACTION_CANCEL,
)

internal const val AGENT_ACTION_LIST = "list"
internal val AGENT_ACTIONS = listOf(AGENT_ACTION_LIST)

internal const val WEB_ACTION_SEARCH = "search"
internal const val WEB_ACTION_FETCH = "fetch"
internal val WEB_ACTIONS = listOf(WEB_ACTION_SEARCH, WEB_ACTION_FETCH)

internal val TODO_ACTIONS = listOf("list", "add", "update", "delete")
internal val GIT_COMMANDS = listOf("status", "diff", "log")

/** Tool allowlist specs and JSON-schema helpers kept separate from tool execution. */
internal fun directorToolSpecs(): List<ToolSpec> = listOf(
    ToolSpec(
        name = "todo",
        description = "Read or update the single global persistent Director to-do list. Plan and " +
            "track the task breakdown here before delegating work to child agents. " +
            "Actions: list, add (text), update (id, optional text/done), delete (id).",
        parameters = objectSchema(
            properties = buildJsonObject {
                put("action", actionProp("One of list, add, update, delete.", TODO_ACTIONS))
                put("id", stringProp("To-do id for update/delete."))
                put("text", stringProp("To-do text for add/update."))
                put("done", booleanProp("Completion flag for update."))
            },
            required = listOf("action"),
        ),
    ),
    ToolSpec(
        name = "web",
        description = "Web access through the phone's selected model provider. Actions: search " +
            "(query max 512, count 1..6 default 5, need_content default false); fetch (http(s) " +
            "url max 2048).",
        parameters = objectSchema(
            properties = buildJsonObject {
                put("action", actionProp("One of search, fetch.", WEB_ACTIONS))
                put("query", stringProp("Search query (max 512 chars)."))
                put("count", integerProp("Result count 1..6, default 5."))
                put("need_content", booleanProp("Fetch page content context instead of links only; default false."))
                put("url", stringProp("http(s) URL to fetch (max 2048 chars)."))
            },
            required = listOf("action"),
        ),
    ),
    ToolSpec(
        name = "project",
        description = "Read-only project inspection, one action per Node route. Actions: list " +
            "(all projects across paired nodes); read (projectId, optional nodeId/path/offset/limit, " +
            "one bounded file or directory lookup); search (literal text: projectId, query, optional " +
            "nodeId/glob/maxResults); grep (regex: projectId, query, optional nodeId/glob/maxResults); " +
            "glob (projectId, pattern, optional nodeId/maxResults); git (projectId, command " +
            "status|diff|log, optional nodeId/path/ref/limit 1..50).",
        parameters = objectSchema(
            properties = buildJsonObject {
                put(
                    "action",
                    actionProp(
                        "One of list, read, search, grep, glob, git.",
                        PROJECT_ACTIONS,
                    ),
                )
                put("projectId", stringProp("Project id (required except list)."))
                put("nodeId", stringProp("Optional pairing node id; required when projectId is ambiguous."))
                put("path", stringProp("Relative path for read or git pathspec."))
                put("offset", integerProp("Line/entry offset for read, default 0."))
                put("limit", integerProp("Read line/entry limit, or git log limit 1..50."))
                put("query", stringProp("Literal text (search) or regex (grep), max 512 chars."))
                put("glob", stringProp("Optional path glob filter for search/grep."))
                put("pattern", stringProp("Glob pattern for glob (max 512 chars)."))
                put(
                    "command",
                    buildJsonObject {
                        put("type", "string")
                        put("description", "Git command: status, diff, or log.")
                        put(
                            "enum",
                            buildJsonArray { GIT_COMMANDS.forEach { add(JsonPrimitive(it)) } },
                        )
                    },
                )
                put("ref", stringProp("Optional git ref for diff/log."))
                put("maxResults", integerProp("Maximum search/grep/glob matches 1..200, default 50."))
            },
            required = listOf("action"),
        ),
    ),
    ToolSpec(
        name = "agent",
        description = "List what each child-agent tier runs on across all paired Agent Nodes: " +
            "one entry per node and tier (small, good, slow) for the executor selected by the " +
            "user on this device, with tier, executor, profileId, configured, provider, modelName, " +
            "effort and role. Action: list.",
        parameters = objectSchema(
            properties = buildJsonObject {
                put("action", actionProp("Must be list.", AGENT_ACTIONS))
            },
            required = listOf("action"),
        ),
    ),
    ToolSpec(
        name = "task",
        description = "Create and manage child agent workers on paired Agent Nodes. Actions: " +
            "start (projectId, tier, name, brief, optional nodeId); list (optional projectId, " +
            "status, limit 1..100 default 20); status (workerId); steer (workerId, message); " +
            "cancel (workerId; user confirmation still applies); wait (taskIds 1..20, optional " +
            "timeoutSeconds 1..120 default $TASK_WAIT_DEFAULT_TIMEOUT_SECONDS). start acts " +
            "immediately. name must be a concise imperative title of what the task does " +
            "(e.g. 'Add login form validation'), never a restatement of the brief. Tier guidance: " +
            "good is the default for nearly everything (implementation, multi-file or cross-module " +
            "work, routine reading and exploration); small only for trivial single-step mechanical " +
            "or lookup subtasks; slow only for architecture, design, plan or diff review, or " +
            "complex analysis - never routine reading or implementation. Briefs must be " +
            "self-contained with objective, starting paths or symbols, constraints, read/write " +
            "scope, acceptance criteria and required evidence; always supply name; " +
            "exploration-only briefs forbid edits. Concurrent tasks must have non-overlapping write " +
            "scopes, and parallel starts must respect the configured max parallel child tasks limit.",
        parameters = objectSchema(
            properties = buildJsonObject {
                put("action", actionProp("One of start, list, status, steer, cancel, wait.", TASK_ACTIONS))
                put("projectId", stringProp("Project id (start, list filter)."))
                put("name", stringProp("Short task name, 1..80 characters, shown in the task list (required for start)."))
                put("nodeId", stringProp("Optional pairing node id to select when several nodes match."))
                put(
                    "tier",
                    buildJsonObject {
                        put("type", "string")
                        put("description", "Child-agent tier: small, good (default), or slow.")
                        put(
                            "enum",
                            buildJsonArray {
                                ChildAgentTier.ordered.forEach { add(JsonPrimitive(it.id)) }
                            },
                        )
                    },
                )
                put("brief", stringProp("Task brief (1..8000 chars)."))
                put("status", stringProp("Optional exact worker status filter for list."))
                put("limit", integerProp("Maximum list results 1..100, default 20."))
                put("workerId", stringProp("Worker id for status/steer/cancel."))
                put("message", stringProp("Steer message (max 8000 chars)."))
                put(
                    "taskIds",
                    stringArrayProp(
                        "Task ids in desired output order; duplicates are removed " +
                            "(1..$TASK_WAIT_MAX_IDS ids).",
                        TASK_WAIT_MAX_IDS,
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
            required = listOf("action"),
        ),
    ),
    ToolSpec(
        name = "memory",
        description = "Manage durable phone-local Director memory (never secrets). Actions: " +
            "write (key, value, optional projectId/kind/importance 1..5/confidence 0..1/tags; ONLY when the user " +
            "explicitly asks to remember or states a durable preference/constraint/key architecture decision, " +
            "never task progress or worker results; disabled in worker_done turns); " +
            "read (optional projectId); forget (key, optional projectId); search (query, optional " +
            "projectId, top_k 1..8, max_tokens 100..600, recency_window_days 1..365); " +
            "consolidate (run the memory consolidation agent to merge duplicates, normalize keys, re-rank importance and prune stale entries; returns real operation counts). " +
            "Kinds: fact, decision, preference, constraint, procedure, entity.",
        parameters = objectSchema(
            properties = buildJsonObject {
                put(
                    "action",
                    actionProp("One of write, read, forget, search, consolidate.", MEMORY_ACTIONS),
                )
                put("key", stringProp("Memory key (max 128 chars)."))
                put("value", stringProp("Memory value (max 1024 chars)."))
                put("projectId", stringProp("Optional project id for project-scoped memory."))
                put("kind", stringProp("Memory kind: fact, decision, preference, constraint, procedure, entity."))
                put("importance", integerProp("Importance 1..5, default 3."))
                put("confidence", numberProp("Confidence 0..1, default 0.8."))
                put("tags", stringArrayProp("Optional tags (max 8, each max 32 chars).", 8))
                put("query", stringProp("Search query for memory search."))
                put("top_k", integerProp("Maximum memories 1..8, default 8."))
                put("max_tokens", integerProp("Estimated token budget 100..600, default 600."))
                put("recency_window_days", integerProp("Recency window 1..365 days, default 30."))
            },
            required = listOf("action"),
        ),
    ),
    ToolSpec(
        name = "schedule",
        description = "Manage phone-local scheduled prompts that run this conversation later. " +
            "Actions: add (name, prompt, kind interval|daily, everyMinutes >= 15 or localTime HH:MM, " +
            "optional projectId/tier); list (all schedules); get (id); update (id plus any subset of " +
            "name/prompt/kind/everyMinutes/localTime/projectId/tier/enabled); cancel (id). " +
            "add and update act immediately.",
        parameters = objectSchema(
            properties = buildJsonObject {
                put(
                    "action",
                    actionProp("One of add, list, get, update, cancel.", SCHEDULE_ACTIONS),
                )
                put("id", stringProp("Schedule id for get/update/cancel."))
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
                put("enabled", booleanProp("Enable/disable for update."))
            },
            required = listOf("action"),
        ),
    ),
)

internal fun actionProp(description: String, allowed: List<String>): JsonObject = buildJsonObject {
    put("type", "string")
    put("description", "$description Allowed: ${allowed.joinToString(", ")}.")
    put(
        "enum",
        buildJsonArray { allowed.forEach { add(JsonPrimitive(it)) } },
    )
}

internal fun objectSchema(properties: JsonObject, required: List<String>): JsonObject =
    buildJsonObject {
        put("type", "object")
        put("properties", properties)
        put("required", buildJsonArray { required.forEach { add(JsonPrimitive(it)) } })
        put("additionalProperties", false)
    }

internal fun stringProp(description: String): JsonObject = buildJsonObject {
    put("type", "string")
    put("description", description)
}

internal fun integerProp(description: String): JsonObject = buildJsonObject {
    put("type", "integer")
    put("description", description)
}

private fun numberProp(description: String): JsonObject = buildJsonObject {
    put("type", "number")
    put("description", description)
}

private fun booleanProp(description: String): JsonObject = buildJsonObject {
    put("type", "boolean")
    put("description", description)
}

internal fun stringArrayProp(description: String, maxItems: Int): JsonObject = buildJsonObject {
    put("type", "array")
    put("description", description)
    put("items", buildJsonObject { put("type", "string") })
    put("minItems", 1)
    put("maxItems", maxItems)
}
