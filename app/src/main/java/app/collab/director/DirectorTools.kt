package app.collab.director

import app.collab.data.ChatStore
import app.collab.data.NodeDataStore
import app.collab.data.SettingsStore
import app.collab.data.TodoStore
import app.collab.data.WorkerSummaryStore
import app.collab.data.trackWorkerMutation
import app.collab.model.ACTIVE_WORKER_STATUSES
import app.collab.model.ChildAgentTier
import app.collab.model.agentFor
import app.collab.model.ModelToolCall
import app.collab.model.PairedNode
import app.collab.model.ProjectInfo
import app.collab.model.ProviderApiException
import app.collab.model.ProviderException
import app.collab.model.ProviderHttpException
import app.collab.model.ProviderSchemaException
import app.collab.model.ProviderTransportException
import app.collab.model.ToolSpec
import app.collab.model.WorkerCreateRequest
import app.collab.model.WorkerSummary
import app.collab.net.DirectorGateway
import app.collab.net.NodeException
import app.collab.net.NodeGateway
import app.collab.net.NodeRouter
import app.collab.net.NodeTransportException
import app.collab.provider.ModelCatalog
import app.collab.provider.ProviderCatalog
import kotlin.coroutines.coroutineContext
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.encodeToJsonElement
import kotlinx.serialization.json.intOrNull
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
) {
    private val todoMutex = Mutex()
    private val taskSteerMutex = Mutex()
    private val taskCancelMutex = Mutex()
    private val nodes = DirectorNodeResolver(cache, workers, gateway, router)

    private val json = Json {
        ignoreUnknownKeys = true
        isLenient = true
        encodeDefaults = true
        explicitNulls = false
        coerceInputValues = true
    }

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
    )

    private val toolSpecs: List<ToolSpec> = directorToolSpecs()

    fun specs(): List<ToolSpec> = toolSpecs

    suspend fun execute(toolCall: ModelToolCall, assistantLocalId: String): String {
        if (toolCall.name !in toolNames) {
            return error("unknown_tool", "Tool '${toolCall.name.take(80)}' is not allowed.")
        }
        val args = parseArgs(toolCall.arguments) ?: return error(
            "invalid_arguments",
            "Tool arguments must be a JSON object.",
        )
        val raw = try {
            when (toolCall.name) {
                "todo" -> todoTool(args, toolCall, assistantLocalId)
                "web_search" -> webSearchTool(args)
                "fetch" -> fetchTool(args)
                "project_list" -> projectListTool()
                "project_read" -> projectReadTool(args)
                "agent_list" -> agentListTool()
                "task" -> taskTool(args, toolCall, assistantLocalId)
                "task_status" -> taskStatusTool(args)
                "task_wait" -> taskWaitTool(args)
                "task_steer" -> taskSteerTool(args, toolCall, assistantLocalId)
                "task_cancel" -> taskCancelTool(args, toolCall, assistantLocalId)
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

    private suspend fun projectListTool(): String {
        val paired = nodes.pairedNodes()
        val projects = ArrayList<Pair<PairedNode, ProjectInfo>>()
        for (node in paired) {
            nodes.ensureCatalog(node)
            for (project in cache.catalog.projects(node.nodeId)) {
                projects += node to project
            }
        }
        return buildJsonObject {
            put(
                "projects",
                buildJsonArray {
                    for ((node, project) in projects) add(projectJson(node, project))
                },
            )
        }.toString()
    }

    private suspend fun projectReadTool(args: JsonObject): String {
        val projectId = args.requireString("projectId")
        val nodeId = args.optionalNodeId()
        val path = args.optionalString("path") ?: ""
        require(!path.contains('\u0000')) { "Invalid path." }
        require(path.length <= 1024) { "Path is too long." }
        val offset = (args.optionalInt("offset") ?: 0).coerceAtLeast(0)
        val limit = (args.optionalInt("limit") ?: 200).coerceIn(1, 2000)
        val node = nodes.resolveProjectNode(projectId, nodeId)
        val (result, _) = nodes.routeOnNode(node.nodeId) {
            gateway.readProject(it, projectId, path, offset, limit)
        }
        return result.toString()
    }

    private suspend fun agentListTool(): String {
        val paired = nodes.pairedNodes()
        val executor = settings.getChildAgentExecutor()
        val entries = ArrayList<JsonObject>()
        for (node in paired) {
            nodes.ensureCatalog(node)
            val catalogAgents = cache.catalog.agents(node.nodeId)
            for (tier in ChildAgentTier.ordered) {
                val agent = catalogAgents.agentFor(tier, executor)
                entries += tierAgentJson(node, tier, executor, agent?.id.orEmpty(), agent)
            }
        }
        return buildJsonObject {
            put("agents", buildJsonArray { entries.forEach(::add) })
        }.toString()
    }

    private suspend fun taskTool(
        args: JsonObject,
        call: ModelToolCall,
        assistantLocalId: String,
    ): String {
        val projectId = args.requireString("projectId")
        val tierId = args.requireString("tier").trim()
        val tier = ChildAgentTier.fromId(tierId) ?: return error(
            "invalid_tier",
            "Unknown tier '$tierId'; use small, good, or slow.",
        )
        val executor = settings.getChildAgentExecutor()
        val nodeFilter = args.optionalNodeId()
        val brief = args.requireString("brief").trim()
        require(brief.isNotEmpty() && brief.length <= 8000) { "Brief must be 1..8000 characters." }

        val candidates = nodes.resolveTaskCandidates(nodeFilter, projectId, tier, executor)
        val chosen = when {
            candidates.isEmpty() -> {
                val available = nodes.availableTaskCandidates(projectId, tier, executor)
                val combos = available.map(NodeTaskCandidate::toComboJson)
                return error(
                    "no_such_agent_or_project",
                    "No paired Agent Node has both tier '$tierId' ($executor) and project '$projectId'.",
                    candidates = combos,
                    available = combos,
                )
            }
            candidates.size == 1 -> candidates.single()
            else -> {
                val combos = candidates.map(NodeTaskCandidate::toComboJson)
                when (val decision = nodeSelectionConfirmation.request(candidates)) {
                    is NodeSelectionDecision.Selected -> candidates.firstOrNull {
                        it.nodeId == decision.nodeId
                    } ?: return error(
                        "node_unspecified",
                        "The selected Agent Node is no longer a candidate.",
                        candidates = combos,
                    )
                    NodeSelectionDecision.Dismissed -> return error(
                        "node_unspecified",
                        "Multiple Agent Nodes match this agent and project; the user dismissed the node picker.",
                        candidates = combos,
                    )
                }
            }
        }

        val profileId = chosen.profileId
        val key = "director:task:$assistantLocalId:${call.id}:${chosen.nodeId}:$projectId:$profileId"
        val requestId = cache.requestIdForKey(key, "worker_create")
        val (worker, connection) = nodes.routeOnNode(chosen.nodeId) { routed ->
            gateway.createWorker(
                connection = routed,
                request = WorkerCreateRequest(
                    requestId = requestId,
                    projectId = projectId,
                    profileId = profileId,
                    brief = brief,
                ),
            )
        }
        val owner = nodes.ownedPaired(connection)
        val current = workers.mergeMutation(connection.nodeId, worker)
        cache.trackWorkerMutation(owner, current)
        chat.upsertWorkerCard(current)
        workers.requestCatchUpCallback?.invoke()
        return workerJson(current, json)
    }

    private suspend fun taskStatusTool(args: JsonObject): String {
        val workerId = args.requireString("workerId")
        val resolved = nodes.resolveWorker(workerId, fetchOnKnownNode = true)
        val worker = resolved.worker
            ?: throw NodeException(404, "unknown_task", "Unknown task id: $workerId")
        val connection = resolved.connection ?: nodes.openConnection(resolved.nodeId)
        val owner = nodes.ownedPaired(connection)
        val current = workers.mergeMutation(resolved.nodeId, worker)
        if (current.status in ACTIVE_WORKER_STATUSES) {
            cache.trackWorkerMutation(owner, current)
        }
        chat.upsertWorkerCard(current)
        return workerJson(current, json)
    }

    private suspend fun taskWaitTool(args: JsonObject): String = executeTaskWaitTool(
        args = args,
        workers = workers,
        gateway = gateway,
        cache = cache,
        chat = chat,
        resolveWorker = { id, slots -> nodes.resolveWorker(id, fetchOnKnownNode = true, slots = slots) },
        openConnection = { nodeId -> nodes.openConnection(nodeId) },
    )

    private suspend fun taskSteerTool(
        args: JsonObject,
        call: ModelToolCall,
        assistantLocalId: String,
    ): String = taskSteerMutex.withLock {
        val workerId = args.requireString("workerId")
        val message = args.requireString("message").trim()
        require(message.isNotEmpty() && message.length <= 8000) { "Message must be 1..8000 characters." }
        val resolved = nodes.resolveWorker(workerId, fetchOnKnownNode = false)
        val key = "director:steer:$assistantLocalId:${call.id}:$workerId"
        val requestId = cache.requestIdForKey(key, "worker_steer")
        val (worker, connection) = nodes.routeOnNode(
            resolved.nodeId,
            expectedDeviceId = resolved.connection?.deviceId,
        ) { routed ->
            gateway.steerWorker(routed, workerId, requestId, message)
        }
        val owner = nodes.ownedPaired(connection)
        val current = workers.mergeMutation(connection.nodeId, worker)
        cache.trackWorkerMutation(owner, current)
        chat.upsertWorkerCard(current)
        workers.requestCatchUpCallback?.invoke()
        return workerJson(current, json)
    }

    private suspend fun taskCancelTool(
        args: JsonObject,
        call: ModelToolCall,
        assistantLocalId: String,
    ): String = taskCancelMutex.withLock {
        val workerId = args.requireString("workerId")
        val resolved = nodes.resolveWorker(workerId, fetchOnKnownNode = false)
        var connection: app.collab.model.NodeConnection? = resolved.connection
        val target = resolved.worker
            ?: workers.get(workerId, resolved.nodeId)
            ?: run {
                val fetched = nodes.routeOnNode(resolved.nodeId) { gateway.getWorker(it, workerId) }
                connection = fetched.second
                fetched.first
            }
        if (connection == null) connection = nodes.openConnection(resolved.nodeId)
        val captured = requireNotNull(connection)
        nodes.ownedPaired(captured)
        val decision = cancelConfirmation.request(target)
        if (decision != TaskCancelDecision.CONFIRMED) {
            return error("user_declined", "User declined to cancel the worker.")
        }
        coroutineContext.ensureActive()
        nodes.ownedPaired(captured)
        val key = "director:cancel:$assistantLocalId:${call.id}:$workerId"
        val requestId = cache.requestIdForKey(key, "worker_abort")
        val (worker, used) = nodes.routeOnNode(
            resolved.nodeId,
            expectedDeviceId = captured.deviceId,
        ) { routed ->
            gateway.abortWorker(routed, workerId, requestId)
        }
        val owner = nodes.ownedPaired(used)
        val current = workers.mergeMutation(used.nodeId, worker)
        cache.trackWorkerMutation(owner, current)
        chat.upsertWorkerCard(current)
        workers.requestCatchUpCallback?.invoke()
        return workerJson(current, json)
    }

    private suspend fun activeProviderId(): String {
        val agent = settings.getAgentSettings()
        return ModelCatalog.resolve(agent.providerId, agent.modelId).providerId
    }

    private suspend fun apiKey(providerId: String): String =
        settings.readApiKey(providerId)?.takeIf { it.isNotBlank() }
            ?: throw MissingApiKeyException(ProviderCatalog.require(providerId).name)

    private fun JsonObject.optionalNodeId(): String? {
        val raw = optionalString("nodeId") ?: return null
        val id = raw.trim()
        require(id.isNotEmpty()) { "nodeId must not be blank." }
        require(id.length <= 64) { "nodeId is too long." }
        return id
    }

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
