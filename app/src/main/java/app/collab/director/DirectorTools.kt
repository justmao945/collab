package app.collab.director

import app.collab.data.ChatStore
import app.collab.data.NodeDataStore
import app.collab.data.SettingsStore
import app.collab.data.TodoStore
import app.collab.data.WorkerSummaryStore
import app.collab.data.trackWorkerMutation
import app.collab.model.ModelToolCall
import app.collab.model.ACTIVE_WORKER_STATUSES
import app.collab.model.NodeAgent
import app.collab.model.NodeIdentity
import app.collab.model.PairedNode
import app.collab.model.ProviderApiException
import app.collab.model.ProviderException
import app.collab.model.ProviderHttpException
import app.collab.model.ProviderSchemaException
import app.collab.model.ProviderTransportException
import app.collab.model.RemoteNodeCachePolicy
import app.collab.model.ToolSpec
import app.collab.model.WorkerCreateRequest
import app.collab.model.WorkerSummary
import app.collab.net.DirectorGateway
import app.collab.net.NodeConnection
import app.collab.net.NodeException
import app.collab.net.NodeGateway
import app.collab.net.NodeTransportException
import app.collab.provider.ModelCatalog
import app.collab.provider.ProviderCatalog
import kotlin.coroutines.coroutineContext
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.KSerializer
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
private class MissingPairingException : Exception("No Agent Node is paired.")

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
) {
    private val todoMutex = Mutex()
    private val taskSteerMutex = Mutex()
    private val taskCancelMutex = Mutex()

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

    /** The native tool schemas are fixed for this registry and reused across every model round. */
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
        return capResult(raw)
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
        val connection = connection()
        val projects = gateway.getProjects(connection)
        if (!cache.replaceProjectsOwnedBy(connection.identity(), projects)) throw pairingChanged()
        return buildJsonObject {
            put(
                "projects",
                buildJsonArray {
                    for (project in projects) {
                        add(
                            buildJsonObject {
                                put("id", project.id)
                                put("name", project.name)
                                put("root", project.root)
                                put("activeWorkers", project.activeWorkers)
                            },
                        )
                    }
                },
            )
        }.toString()
    }

    private suspend fun projectReadTool(args: JsonObject): String {
        val connection = connection()
        val projectId = args.requireString("projectId")
        val path = args.optionalString("path") ?: ""
        require(!path.contains('\u0000')) { "Invalid path." }
        require(path.length <= 1024) { "Path is too long." }
        val offset = (args.optionalInt("offset") ?: 0).coerceAtLeast(0)
        val limit = (args.optionalInt("limit") ?: 200).coerceIn(1, 2000)
        val result = gateway.readProject(connection, projectId, path, offset, limit)
        ensureOwned(connection)
        return result.toString()
    }

    private suspend fun agentListTool(): String {
        val connection = connection()
        val agents = gateway.getAgents(connection)
        if (!cache.replaceAgentsOwnedBy(connection.identity(), agents)) throw pairingChanged()
        return buildJsonObject {
            put(
                "agents",
                buildJsonArray {
                    for (agent in agents) add(agentJson(agent))
                },
            )
        }.toString()
    }

    private suspend fun taskTool(
        args: JsonObject,
        call: ModelToolCall,
        assistantLocalId: String,
    ): String {
        val connection = connection()
        val projectId = args.requireString("projectId")
        val profileId = args.requireString("profileId")
        val brief = args.requireString("brief").trim()
        require(brief.isNotEmpty() && brief.length <= 8000) { "Brief must be 1..8000 characters." }
        ensureOwned(connection)
        val key = "director:task:$assistantLocalId:${call.id}:$projectId:$profileId"
        val requestId = cache.requestIdForKey(key, "worker_create")
        val worker = gateway.createWorker(
            connection = connection,
            request = WorkerCreateRequest(
                requestId = requestId,
                projectId = projectId,
                profileId = profileId,
                brief = brief,
            ),
        )
        val owner = ownedPaired(connection)
        // An idempotent create replay can return stale queued; never overwrite newer poll state.
        val current = workers.mergeMutation(worker)
        cache.trackWorkerMutation(owner, current)
        chat.upsertWorkerCard(current)
        workers.requestCatchUpCallback?.invoke()
        return workerJson(current)
    }

    private suspend fun taskStatusTool(args: JsonObject): String {
        val connection = connection()
        val workerId = args.requireString("workerId")
        ensureOwned(connection)
        val worker = gateway.getWorker(connection, workerId)
        val owner = ownedPaired(connection)
        val current = workers.mergeMutation(worker)
        if (current.status in ACTIVE_WORKER_STATUSES) {
            cache.trackWorkerMutation(owner, current)
        }
        chat.upsertWorkerCard(current)
        return workerJson(current)
    }

    private suspend fun taskWaitTool(args: JsonObject): String = executeTaskWaitTool(
        args = args,
        workers = workers,
        gateway = gateway,
        cache = cache,
        chat = chat,
        openConnection = ::connection,
    )

    private suspend fun taskSteerTool(
        args: JsonObject,
        call: ModelToolCall,
        assistantLocalId: String,
    ): String = taskSteerMutex.withLock {
        val connection = connection()
        val workerId = args.requireString("workerId")
        val message = args.requireString("message").trim()
        require(message.isNotEmpty() && message.length <= 8000) { "Message must be 1..8000 characters." }
        ensureOwned(connection)
        val key = "director:steer:$assistantLocalId:${call.id}:$workerId"
        val requestId = cache.requestIdForKey(key, "worker_steer")
        val worker = gateway.steerWorker(connection, workerId, requestId, message)
        val owner = ownedPaired(connection)
        val current = workers.mergeMutation(worker)
        cache.trackWorkerMutation(owner, current)
        chat.upsertWorkerCard(current)
        workers.requestCatchUpCallback?.invoke()
        return workerJson(current)
    }

    private suspend fun taskCancelTool(
        args: JsonObject,
        call: ModelToolCall,
        assistantLocalId: String,
    ): String = taskCancelMutex.withLock {
        val connection = connection()
        val workerId = args.requireString("workerId")
        ensureOwned(connection)
        // No model-supplied argument can bypass the app-level confirmation dialog.
        val target = workers.get(workerId) ?: gateway.getWorker(connection, workerId)
        ensureOwned(connection)
        val decision = cancelConfirmation.request(target)
        if (decision != TaskCancelDecision.CONFIRMED) {
            return error("user_declined", "User declined to cancel the worker.")
        }
        coroutineContext.ensureActive()
        ensureOwned(connection)
        val key = "director:cancel:$assistantLocalId:${call.id}:$workerId"
        val requestId = cache.requestIdForKey(key, "worker_abort")
        val worker = gateway.abortWorker(connection, workerId, requestId)
        val owner = ownedPaired(connection)
        val current = workers.mergeMutation(worker)
        cache.trackWorkerMutation(owner, current)
        chat.upsertWorkerCard(current)
        workers.requestCatchUpCallback?.invoke()
        return workerJson(current)
    }

    private suspend fun activeProviderId(): String {
        val agent = settings.getAgentSettings()
        return ModelCatalog.resolve(agent.providerId, agent.modelId).providerId
    }

    private suspend fun apiKey(providerId: String): String =
        settings.readApiKey(providerId)?.takeIf { it.isNotBlank() }
            ?: throw MissingApiKeyException(ProviderCatalog.require(providerId).name)

    private suspend fun connection(): NodeConnection {
        val paired = cache.getPaired() ?: throw MissingPairingException()
        return NodeConnection(
            nodeId = paired.nodeId,
            origin = paired.origin,
            nodeName = paired.nodeName,
            deviceId = paired.deviceId,
            token = paired.token,
        )
    }

    /** Fails closed when the pairing or device identity changed while a Node call was in flight. */
    private suspend fun ensureOwned(connection: NodeConnection) {
        ownedPaired(connection)
    }

    private suspend fun ownedPaired(connection: NodeConnection): PairedNode {
        val paired = cache.getPaired()
        if (!RemoteNodeCachePolicy.ownsCache(paired, connection.nodeId, connection.deviceId)) {
            throw pairingChanged()
        }
        return paired!!
    }

    private fun NodeConnection.identity() = NodeIdentity(nodeId.trim(), deviceId)

    private fun pairingChanged(): NodeException =
        NodeException(0, "pairing_changed", "Agent Node pairing changed during the request.")

    private fun parseArgs(raw: String): JsonObject? {
        val trimmed = raw.trim()
        if (trimmed.isEmpty()) return JsonObject(emptyMap())
        return runCatching { json.parseToJsonElement(trimmed) as? JsonObject }.getOrNull()
    }

    private fun todoJson(todo: app.collab.db.TodoEntity): JsonObject = buildJsonObject {
        put("id", todo.id)
        put("text", todo.text)
        put("done", todo.done)
        put("createdAt", todo.createdAt)
        put("updatedAt", todo.updatedAt)
    }

    private fun agentJson(agent: NodeAgent): JsonObject {
        @Suppress("UNCHECKED_CAST")
        val serializer = NodeAgent.serializer() as KSerializer<NodeAgent>
        return json.encodeToJsonElement(serializer, agent) as JsonObject
    }

    private fun workerJson(worker: WorkerSummary): String =
        json.encodeToString(WorkerSummary.serializer(), worker)

    private fun error(code: String, message: String): String =
        buildJsonObject {
            put(
                "error",
                buildJsonObject {
                    put("code", code)
                    put("message", message.take(600))
                },
            )
        }.toString()

    private fun capResult(raw: String): String {
        if (raw.length <= MAX_TOOL_RESULT_CHARS) return raw
        return buildJsonObject {
            put("truncated", true)
            put("originalLength", raw.length)
            put("content", raw.take(MAX_TOOL_RESULT_CHARS))
        }.toString()
    }

    companion object {
        const val MAX_TOOL_RESULT_CHARS = 60_000
    }
}
