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
    val memory: MemoryStore = MemoryStore(settings, clock),
    val schedules: ScheduleStore = ScheduleStore(settings, clock),
    private val approvalConfirmation: ApprovalConfirmation = DeclineApprovalConfirmation,
) {
    private val todoMutex = kotlinx.coroutines.sync.Mutex()
    internal val nodes = DirectorNodeResolver(cache, workers, gateway, router)
    private val gate = DirectorTaskGate(
        autoApprove = { settings.isAutoApprove() },
        confirmation = approvalConfirmation,
    )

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
        gate = gate,
        json = json,
    )
    private val memoryTools = DirectorMemoryTools(memory, schedules, gate)
    private val searchTools = DirectorSearchTools(nodes, gateway, workers, json)

    /** Current project scope used for bounded memory injection; updated by project-scoped tools. */
    @Volatile
    var currentProjectId: String? = null
        private set

    val toolNames: Set<String> = setOf(
        "todo",
        "web_search",
        "fetch",
        "project_list",
        "project_read",
        "agent_list",
        "task",
        "task_status",
        "task_wait",
        "task_steer",
        "task_cancel",
        "task_list",
        "project_grep",
        "project_glob",
        "memory_write",
        "memory_list",
        "memory_forget",
        "schedule_add",
        "schedule_list",
        "schedule_cancel",
    )

    private val toolSpecs: List<ToolSpec> = directorToolSpecs()

    fun specs(): List<ToolSpec> = toolSpecs

    suspend fun memorySection(): String = memory.injection(currentProjectId)

    suspend fun workerDoneMessage(workerId: String): String = searchTools.workerDoneMessage(workerId)

    fun workerDoneBaseMessage(workerId: String): String =
        searchTools.workerDoneBaseMessage(workerId)

    suspend fun workerDoneDigest(workerId: String): String? =
        searchTools.workerDoneDigest(workerId)

    suspend fun projectAvailable(projectId: String?): Boolean = nodeTools.projectAvailable(projectId)

    suspend fun execute(toolCall: ModelToolCall, assistantLocalId: String): String {
        if (toolCall.name !in toolNames) {
            return error("unknown_tool", "Tool '${toolCall.name.take(80)}' is not allowed.")
        }
        val args = parseArgs(toolCall.arguments) ?: return error(
            "invalid_arguments",
            "Tool arguments must be a JSON object.",
        )
        recordProjectScope(args)
        val raw = try {
            when (toolCall.name) {
                "todo" -> todoTool(args, toolCall, assistantLocalId)
                "web_search" -> webSearchTool(args)
                "fetch" -> fetchTool(args)
                "project_list" -> nodeTools.projectListTool()
                "project_read" -> nodeTools.projectReadTool(args)
                "agent_list" -> nodeTools.agentListTool()
                "task" -> nodeTools.taskTool(args, toolCall, assistantLocalId)
                "task_status" -> nodeTools.taskStatusTool(args)
                "task_wait" -> nodeTools.taskWaitTool(args)
                "task_steer" -> nodeTools.taskSteerTool(args, toolCall, assistantLocalId)
                "task_cancel" -> nodeTools.taskCancelTool(args, toolCall, assistantLocalId)
                "task_list" -> searchTools.taskListTool(args)
                "project_grep" -> searchTools.projectGrepTool(args)
                "project_glob" -> searchTools.projectGlobTool(args)
                "memory_write" -> memoryTools.memoryWrite(args)
                "memory_list" -> memoryTools.memoryList(args)
                "memory_forget" -> memoryTools.memoryForget(args)
                "schedule_add" -> memoryTools.scheduleAdd(args)
                "schedule_list" -> memoryTools.scheduleList()
                "schedule_cancel" -> memoryTools.scheduleCancel(args)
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

    private suspend fun todoTool(
        args: JsonObject,
        call: ModelToolCall,
        assistantLocalId: String,
    ): String = todoMutex.withLock {
        val action = args.requireString("action")
        return when (action) {
            "list" -> buildJsonObject {
                put(
                    "todos",
                    buildJsonArray {
                        for (todo in todos.list()) add(app.collab.director.todoJson(todo))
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
                buildJsonObject { put("todo", app.collab.director.todoJson(updated)) }.toString()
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
