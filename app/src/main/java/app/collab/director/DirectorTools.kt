package app.collab.director

import app.collab.data.ChatStore
import app.collab.data.MemoryStore
import app.collab.data.NodeDataStore
import app.collab.data.ScheduleStore
import app.collab.data.SettingsStore
import app.collab.data.TodoStore
import app.collab.data.WorkerSummaryStore
import app.collab.model.ModelToolCall
import app.collab.model.ProviderApiException
import app.collab.model.ProviderException
import app.collab.model.ProviderHttpException
import app.collab.model.ProviderSchemaException
import app.collab.model.ProviderTransportException
import app.collab.model.ToolSpec
import app.collab.net.DirectorGateway
import app.collab.net.NodeException
import app.collab.net.NodeGateway
import app.collab.net.NodeRouter
import app.collab.net.NodeTransportException
import app.collab.provider.ModelCatalog
import app.collab.provider.ProviderCatalog
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

private class MissingApiKeyException(providerName: String) :
    Exception("No $providerName API key is saved.")

data class WorkerDoneContent(
    val baseMessage: String,
    val content: String,
    val digest: String? = null,
)

/**
 * Strict allowlisted native Director tools. Every result is a JSON object string; failures are
 * JSON error objects rather than process exceptions. No bash, eval, arbitrary file paths, or
 * device control tools exist here.
 */
class DirectorTools(
    private val todos: TodoStore,
    private val settings: SettingsStore,
    private val cache: NodeDataStore,
    private val workers: WorkerSummaryStore,
    private val gateway: NodeGateway,
    private val directorGateway: DirectorGateway,
    private val chat: ChatStore,
    private val clock: () -> Long = System::currentTimeMillis,
    private val cancelConfirmation: TaskCancelConfirmation = DeclineTaskCancelConfirmation,
    private val router: NodeRouter = NodeRouter(),
    private val nodeSelectionConfirmation: NodeSelectionConfirmation = DismissNodeSelectionConfirmation,
    val memory: MemoryStore,
    val schedules: ScheduleStore = ScheduleStore(settings, clock),
    memoryMaintenance: MemoryMaintenance? = null,
) {
    private val todoMutex = kotlinx.coroutines.sync.Mutex()
    internal val nodes = DirectorNodeResolver(cache, workers, gateway, router)
    private val dedupe = DirectorTaskDedupe()

    private val json = Json {
        ignoreUnknownKeys = true
        isLenient = true
        encodeDefaults = true
        explicitNulls = false
        coerceInputValues = true
    }
    private val nodeTools = DirectorNodeTools(
        settings = settings,
        cache = cache,
        workers = workers,
        gateway = gateway,
        chat = chat,
        clock = clock,
        cancelConfirmation = cancelConfirmation,
        nodeSelectionConfirmation = nodeSelectionConfirmation,
        nodes = nodes,
        dedupe = dedupe,
        json = json,
    )
    private val maintenance = memoryMaintenance ?: MemoryMaintenance(settings, memory, directorGateway, clock)
    private val memoryTools = DirectorMemoryTools(memory, schedules, maintenance)
    private val searchTools = DirectorSearchTools(nodes, gateway, workers, json)

    /** Current project scope used for bounded memory injection; updated by project-scoped tools. */
    @Volatile
    var currentProjectId: String? = null
        private set

    val toolNames: Set<String> = setOf(
        "todo",
        "web",
        "project",
        "agent",
        "task",
        "memory",
        "schedule",
    )

    private val toolSpecs: List<ToolSpec> = directorToolSpecs()

    fun specs(): List<ToolSpec> = toolSpecs

    suspend fun memorySection(query: String? = null): String = memory.injection(currentProjectId, query)

    suspend fun workerDoneMessage(workerId: String): String = searchTools.workerDoneMessage(workerId)

    fun workerDoneBaseMessage(workerId: String): String = searchTools.workerDoneBaseMessage(workerId)

    suspend fun workerDoneDigest(workerId: String): String? = searchTools.workerDoneDigest(workerId)

    /** Base message plus memory-only result digest (never persisted to Room). */
    suspend fun workerDoneContent(workerId: String): WorkerDoneContent {
        val base = searchTools.workerDoneBaseMessage(workerId)
        val result = searchTools.fetchWorkerResult(workerId)
            ?: return WorkerDoneContent(base, base, null)
        val digest = searchTools.digestText(workerId, result)
        return WorkerDoneContent(base, "$base\n\n$digest", digest)
    }

    internal suspend fun workerProjectId(workerId: String): String? {
        workers.get(workerId)?.projectId?.takeIf { it.isNotBlank() }?.let { return it }
        return try {
            nodes.resolveWorker(workerId, fetchOnKnownNode = true).worker?.projectId
                ?.takeIf { it.isNotBlank() }
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            null
        }
    }

    suspend fun projectAvailable(projectId: String?): Boolean = nodeTools.projectAvailable(projectId)

    suspend fun execute(
        toolCall: ModelToolCall,
        assistantLocalId: String,
        trackProjectScope: Boolean = true,
        allowMemoryWrite: Boolean = true,
    ): String {
        if (toolCall.name !in toolNames) {
            return error("unknown_tool", "Tool '${toolCall.name.take(80)}' is not allowed.")
        }
        val args = parseArgs(toolCall.arguments) ?: return error(
            "invalid_arguments",
            "Tool arguments must be a JSON object.",
        )
        if (trackProjectScope) recordProjectScope(args)
        val raw = try {
            when (toolCall.name) {
                "todo" -> todoTool(args, toolCall, assistantLocalId)
                "web" -> webTool(args)
                "project" -> projectTool(args)
                "agent" -> agentTool(args)
                "task" -> taskTool(args, toolCall, assistantLocalId)
                "memory" -> memoryTool(args, allowWrite = allowMemoryWrite)
                "schedule" -> scheduleTool(args)
                else -> error("unknown_tool", "Tool is not allowed.")
            }
        } catch (e: ToolErrorException) {
            error(e.code, e.message.orEmpty(), e.candidates)
        } catch (e: CancellationException) {
            throw e
        } catch (e: MissingApiKeyException) {
            error("missing_api_key", e.message.orEmpty())
        } catch (e: MissingPairingException) {
            error("not_paired", e.message.orEmpty())
        } catch (e: ProviderHttpException) {
            error("provider_http_${e.status}", e.message ?: "Provider HTTP error")
        } catch (e: ProviderTransportException) {
            error("provider_transport_error", e.message ?: "Provider transport error")
        } catch (e: ProviderApiException) {
            error("provider_error", e.message ?: "Provider error")
        } catch (e: ProviderSchemaException) {
            error("provider_schema_error", e.message ?: "Provider schema error")
        } catch (e: ProviderException) {
            error("provider_error", e.message ?: "Provider error")
        } catch (e: NodeException) {
            error(e.code ?: "node_error", e.message)
        } catch (e: NodeTransportException) {
            error("node_transport_error", e.message ?: "Agent Node transport error")
        } catch (e: IllegalArgumentException) {
            error("invalid_arguments", e.message ?: "Invalid tool arguments.")
        } catch (e: Exception) {
            error("tool_failed", e.message ?: "Tool failed.")
        }
        return capToolResult(raw)
    }

    private suspend fun projectTool(args: JsonObject): String {
        val action = args.requireAction(PROJECT_ACTIONS)
        val allowed = when (action) {
            PROJECT_ACTION_LIST -> setOf("action")
            PROJECT_ACTION_READ -> setOf("action", "projectId", "nodeId", "path", "offset", "limit")
            PROJECT_ACTION_SEARCH -> setOf(
                "action", "projectId", "nodeId", "query", "glob", "maxResults",
            )
            PROJECT_ACTION_GREP -> setOf(
                "action", "projectId", "nodeId", "query", "glob", "maxResults",
            )
            PROJECT_ACTION_GLOB -> setOf(
                "action", "projectId", "nodeId", "pattern", "maxResults",
            )
            PROJECT_ACTION_GIT -> setOf(
                "action", "projectId", "nodeId", "command", "path", "ref", "limit",
            )
            else -> emptySet()
        }
        args.rejectUnknownKeys(allowed)
        return when (action) {
            PROJECT_ACTION_LIST -> nodeTools.projectListTool()
            PROJECT_ACTION_READ -> nodeTools.projectReadTool(args)
            else -> searchTools.projectAction(action, args)
        }
    }

    private suspend fun agentTool(args: JsonObject): String {
        args.requireAction(AGENT_ACTIONS)
        args.rejectUnknownKeys(setOf("action"))
        return nodeTools.agentListTool()
    }

    private suspend fun webTool(args: JsonObject): String {
        val action = args.requireAction(WEB_ACTIONS)
        return when (action) {
            WEB_ACTION_SEARCH -> {
                args.rejectUnknownKeys(setOf("action", "query", "count", "need_content"))
                webSearchTool(args)
            }
            WEB_ACTION_FETCH -> {
                args.rejectUnknownKeys(setOf("action", "url"))
                fetchTool(args)
            }
            else -> throw IllegalArgumentException("Unsupported web action '$action'.")
        }
    }

    private suspend fun taskTool(
        args: JsonObject,
        call: ModelToolCall,
        assistantLocalId: String,
    ): String {
        val action = args.requireAction(TASK_ACTIONS)
        val allowed = when (action) {
            TASK_ACTION_START -> setOf("action", "projectId", "nodeId", "tier", "name", "brief")
            TASK_ACTION_LIST -> setOf("action", "projectId", "status", "limit")
            TASK_ACTION_STATUS -> setOf("action", "workerId")
            TASK_ACTION_STEER -> setOf("action", "workerId", "message")
            TASK_ACTION_CANCEL -> setOf("action", "workerId")
            TASK_ACTION_WAIT -> setOf("action", "taskIds", "timeoutSeconds")
            else -> emptySet()
        }
        args.rejectUnknownKeys(allowed)
        return when (action) {
            TASK_ACTION_START -> nodeTools.taskStartTool(args, call, assistantLocalId)
            TASK_ACTION_LIST -> searchTools.taskListTool(args)
            TASK_ACTION_STATUS -> nodeTools.taskStatusTool(args)
            TASK_ACTION_STEER -> nodeTools.taskSteerTool(args, call, assistantLocalId)
            TASK_ACTION_CANCEL -> nodeTools.taskCancelTool(args, call, assistantLocalId)
            TASK_ACTION_WAIT -> nodeTools.taskWaitTool(args)
            else -> throw IllegalArgumentException("Unsupported task action '$action'.")
        }
    }

    private suspend fun memoryTool(args: JsonObject, allowWrite: Boolean = true): String {
        val action = args.requireAction(MEMORY_ACTIONS)
        val allowed = when (action) {
            MEMORY_ACTION_WRITE -> setOf(
                "action", "key", "value", "projectId", "kind", "importance", "confidence", "tags",
            )
            MEMORY_ACTION_READ -> setOf("action", "projectId")
            MEMORY_ACTION_FORGET -> setOf("action", "key", "projectId")
            MEMORY_ACTION_SEARCH -> setOf(
                "action", "query", "projectId", "top_k", "max_tokens", "recency_window_days",
            )
            MEMORY_ACTION_CONSOLIDATE -> setOf("action")
            else -> emptySet()
        }
        args.rejectUnknownKeys(allowed)
        if (action == MEMORY_ACTION_WRITE && !allowWrite) {
            return error(
                "memory_write_disabled",
                "memory write is disabled during worker_done completion turns; " +
                    "summarize the result in the reply and save memory only when the user explicitly asks.",
            )
        }
        return memoryTools.memoryTool(action, args)
    }

    private suspend fun scheduleTool(args: JsonObject): String {
        val action = args.requireAction(SCHEDULE_ACTIONS)
        val allowed = when (action) {
            SCHEDULE_ACTION_ADD -> setOf(
                "action", "name", "prompt", "kind", "everyMinutes", "localTime", "projectId", "tier",
            )
            SCHEDULE_ACTION_LIST -> setOf("action")
            SCHEDULE_ACTION_GET -> setOf("action", "id")
            SCHEDULE_ACTION_UPDATE -> setOf(
                "action", "id", "name", "prompt", "kind", "everyMinutes", "localTime",
                "projectId", "tier", "enabled",
            )
            SCHEDULE_ACTION_CANCEL -> setOf("action", "id")
            else -> emptySet()
        }
        args.rejectUnknownKeys(allowed)
        return memoryTools.scheduleTool(action, args)
    }

    private suspend fun todoTool(
        args: JsonObject,
        call: ModelToolCall,
        assistantLocalId: String,
    ): String {
        val action = args.requireAction(TODO_ACTIONS)
        val allowed = when (action) {
            "list" -> setOf("action")
            "add" -> setOf("action", "text")
            "update" -> setOf("action", "id", "text", "done")
            "delete" -> setOf("action", "id")
            else -> emptySet()
        }
        args.rejectUnknownKeys(allowed)
        return todoMutex.withLock {
            when (action) {
                "list" -> buildJsonObject {
                    put(
                        "todos",
                        buildJsonArray {
                            for (todo in todos.list()) add(todoJson(todo))
                        },
                    )
                }.toString()

                "add" -> {
                    val text = args.requireString("text")
                    require(text.trim().length <= TodoStore.MAX_TEXT_LENGTH) { "To-do text is too long." }
                    val key = "director:todo:add:$assistantLocalId:${call.id}"
                    val todoId = cache.requestIdForKey(key, "todo_add")
                    val todo = todos.add(text, todoId)
                    buildJsonObject { put("todo", todoJson(todo)) }.toString()
                }

                "update" -> {
                    val id = args.requireString("id")
                    val text = args.optionalString("text")
                    val done = args.optionalBoolean("done")
                    val updated = todos.update(id, text, done)
                        ?: return error("not_found", "To-do item not found.")
                    buildJsonObject { put("todo", todoJson(updated)) }.toString()
                }

                "delete" -> {
                    val id = args.requireString("id")
                    if (!todos.delete(id)) return error("not_found", "To-do item not found.")
                    buildJsonObject {
                        put("deleted", true)
                        put("id", id)
                    }.toString()
                }

                else -> throw IllegalArgumentException("Unsupported todo action.")
            }
        }
    }

    private suspend fun webSearchTool(args: JsonObject): String {
        val query = args.requireString("query").trim()
        require(query.length <= 512) { "Search query is too long." }
        val count = args.optionalInt("count") ?: 5
        require(count in 1..6) { "Search count must be 1..6." }
        val needContent = args.optionalBoolean("need_content") ?: false
        val providerId = activeProviderId()
        return directorGateway.webSearch(
            providerId = providerId,
            apiKey = apiKey(providerId),
            query = query,
            count = count,
            needContent = needContent,
        )
    }

    private suspend fun fetchTool(args: JsonObject): String {
        val url = args.requireString("url").trim()
        require(url.length <= 2048) { "URL is too long." }
        require(url.startsWith("https://") || url.startsWith("http://")) {
            "Only http(s) URLs can be fetched."
        }
        val providerId = activeProviderId()
        return directorGateway.fetch(providerId, apiKey(providerId), url)
    }

    private fun recordProjectScope(args: JsonObject) {
        val raw = args.raw("projectId") ?: return
        val value = (raw as? kotlinx.serialization.json.JsonPrimitive)
            ?.takeIf { it.isString }?.content?.trim()
        if (!value.isNullOrEmpty()) currentProjectId = value
    }

    private suspend fun activeProviderId(): String {
        val agent = settings.getAgentSettings()
        return ModelCatalog.resolve(agent.providerId, agent.modelId).providerId
    }

    private suspend fun apiKey(providerId: String): String =
        settings.readApiKey(providerId)?.takeIf { it.isNotBlank() }
            ?: throw MissingApiKeyException(ProviderCatalog.require(providerId).name)

    private fun parseArgs(raw: String): JsonObject? {
        val trimmed = raw.trim()
        if (trimmed.isEmpty()) return JsonObject(emptyMap())
        return runCatching { json.parseToJsonElement(trimmed) as? JsonObject }.getOrNull()
    }

    private fun error(
        code: String,
        message: String,
        candidates: List<JsonObject>? = null,
        available: List<JsonObject>? = null,
    ): String = toolErrorJson(code, message, candidates, available)

    companion object {
        const val MAX_TOOL_RESULT_CHARS = 60_000
    }
}
