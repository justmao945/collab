package app.collab.director

import app.collab.data.ChatStore
import app.collab.data.NodeDataStore
import app.collab.data.SettingsStore
import app.collab.data.TodoStore
import app.collab.data.mergeMutationWorker
import app.collab.model.ChildProfile
import app.collab.model.ModelToolCall
import app.collab.model.ProfileWriteRequest
import app.collab.model.ProviderApiException
import app.collab.model.ProviderException
import app.collab.model.ProviderHttpException
import app.collab.model.ProviderSchemaException
import app.collab.model.ProviderTransportException
import app.collab.model.ToolSpec
import app.collab.model.WorkerCreateRequest
import app.collab.model.WorkerSnapshot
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
        "worker_profile_list",
        "delegate_task",
        "task_status",
        "task_result",
        "task_steer",
        "task_cancel",
    )

    fun specs(): List<ToolSpec> = listOf(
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
            description = "List child agent profiles from the paired Agent Node.",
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
                    put("profileId", stringProp("Child agent profile id."))
                    put("modelAlias", stringProp("Optional model alias override."))
                    put("effort", stringProp("Optional thinking effort override."))
                    put("brief", stringProp("Task brief (max 8000 chars)."))
                },
                required = listOf("projectId", "profileId", "brief"),
            ),
        ),
        ToolSpec(
            name = "task_status",
            description = "Get the current worker snapshot from the paired Agent Node.",
            parameters = objectSchema(
                properties = buildJsonObject { put("workerId", stringProp("Worker id.")) },
                required = listOf("workerId"),
            ),
        ),
        ToolSpec(
            name = "task_result",
            description = "Get the worker result, error, changed paths and test evidence.",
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
                "todo" -> todoTool(args)
                "web_search" -> webSearchTool(args)
                "fetch" -> fetchTool(args)
                "project_list" -> projectListTool()
                "project_read" -> projectReadTool(args)
                "worker_profile_list" -> workerProfileListTool()
                "delegate_task" -> delegateTaskTool(args, toolCall, assistantLocalId)
                "task_status" -> taskStatusTool(args)
                "task_result" -> taskResultTool(args)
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

    private suspend fun todoTool(args: JsonObject): String = todoMutex.withLock {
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
                val todo = todos.add(args.requireString("text"))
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
        cache.replaceProjects(projects)
        return buildJsonObject {
            put(
                "projects",
                buildJsonArray {
                    for (project in projects) {
                        add(
                            buildJsonObject {
                                put("id", project.id)
                                put("name", project.name)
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
        return result.toString()
    }

    private suspend fun workerProfileListTool(): String {
        val connection = connection()
        val profiles = gateway.getProfiles(connection)
        cache.replaceProfiles(profiles)
        return buildJsonObject {
            put(
                "profiles",
                buildJsonArray {
                    for (profile in profiles) add(profileJson(profile))
                },
            )
        }.toString()
    }

    private suspend fun delegateTaskTool(
        args: JsonObject,
        call: ModelToolCall,
        assistantLocalId: String,
    ): String {
        val connection = connection()
        val projectId = args.requireString("projectId")
        val profileId = args.requireString("profileId")
        val brief = args.requireString("brief").trim()
        require(brief.isNotEmpty() && brief.length <= 8000) { "Brief must be 1..8000 characters." }
        val modelAlias = args.optionalString("modelAlias")?.trim()?.takeIf { it.isNotEmpty() }
        val effort = args.optionalString("effort")?.trim()?.takeIf { it.isNotEmpty() }
        val key = "director:delegate:$assistantLocalId:${call.id}:$projectId:$profileId"
        val requestId = cache.requestIdForKey(key, "worker_create")
        val worker = gateway.createWorker(
            connection = connection,
            request = WorkerCreateRequest(
                requestId = requestId,
                projectId = projectId,
                profileId = profileId,
                modelAlias = modelAlias,
                effort = effort,
                brief = brief,
            ),
        )
        // An idempotent create replay can return stale queued; never overwrite newer sync state.
        val current = cache.mergeMutationWorker(worker)
        chat.upsertWorkerCard(current)
        return workerJson(current)
    }

    private suspend fun taskStatusTool(args: JsonObject): String {
        val connection = connection()
        val workerId = args.requireString("workerId")
        val worker = gateway.getWorker(connection, workerId)
        val current = cache.mergeMutationWorker(worker)
        chat.upsertWorkerCard(current)
        return workerJson(worker)
    }

    private suspend fun taskResultTool(args: JsonObject): String {
        val connection = connection()
        val workerId = args.requireString("workerId")
        val worker = gateway.getWorker(connection, workerId)
        val current = cache.mergeMutationWorker(worker)
        chat.upsertWorkerCard(current)
        return buildJsonObject {
            put("id", worker.id)
            put("status", worker.status)
            put("result", worker.result ?: "")
            put("error", worker.error ?: "")
            put("changedPaths", json.encodeToJsonElement(worker.changedPaths))
            put("testEvidence", json.encodeToJsonElement(worker.testEvidence))
            put("turn", worker.turn)
            put("currentActivity", worker.currentActivity)
            put("updatedAt", worker.updatedAt)
        }.toString()
    }

    private suspend fun taskSteerTool(
        args: JsonObject,
        call: ModelToolCall,
        assistantLocalId: String,
    ): String = taskSteerMutex.withLock {
        val connection = connection()
        val workerId = args.requireString("workerId")
        val message = args.requireString("message").trim()
        require(message.isNotEmpty() && message.length <= 8000) { "Message must be 1..8000 characters." }
        val key = "director:steer:$assistantLocalId:${call.id}:$workerId"
        val requestId = cache.requestIdForKey(key, "worker_steer")
        val worker = gateway.steerWorker(connection, workerId, requestId, message)
        val current = cache.mergeMutationWorker(worker)
        chat.upsertWorkerCard(current)
        return workerJson(current)
    }

    private suspend fun taskCancelTool(
        args: JsonObject,
        call: ModelToolCall,
        assistantLocalId: String,
    ): String = taskCancelMutex.withLock {
        val connection = connection()
        val workerId = args.requireString("workerId")
        // No model-supplied argument can bypass the app-level confirmation dialog.
        val cached = cache.getWorker(workerId)
        val target = if (cached != null && cached.name.isNotBlank() && cached.brief.isNotBlank()) {
            cached
        } else {
            runCatching { gateway.getWorker(connection, workerId) }.getOrNull()
                ?: cached
                ?: gateway.getWorker(connection, workerId)
        }
        val decision = cancelConfirmation.request(target)
        if (decision != TaskCancelDecision.CONFIRMED) {
            return error("user_declined", "User declined to cancel the worker.")
        }
        coroutineContext.ensureActive()
        val key = "director:cancel:$assistantLocalId:${call.id}:$workerId"
        val requestId = cache.requestIdForKey(key, "worker_abort")
        val worker = gateway.abortWorker(connection, workerId, requestId)
        val current = cache.mergeMutationWorker(worker)
        chat.upsertWorkerCard(current)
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
            origin = paired.origin,
            nodeName = paired.nodeName,
            deviceId = paired.deviceId,
            token = paired.token,
        )
    }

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

    private fun profileJson(profile: ChildProfile): JsonObject {
        @Suppress("UNCHECKED_CAST")
        val serializer = ChildProfile.serializer() as KSerializer<ChildProfile>
        return json.encodeToJsonElement(serializer, profile) as JsonObject
    }

    private fun workerJson(worker: WorkerSnapshot): String =
        json.encodeToString(WorkerSnapshot.serializer(), worker)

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

    private fun JsonObject.raw(name: String): JsonElement? = this[name]

    private fun JsonObject.optionalString(name: String): String? {
        val element = raw(name) ?: return null
        if (element is JsonNull) return null
        val primitive = element as? JsonPrimitive
            ?: throw IllegalArgumentException("$name must be a string.")
        if (!primitive.isString) throw IllegalArgumentException("$name must be a string.")
        return primitive.content
    }

    private fun JsonObject.requireString(name: String, allowEmpty: Boolean = false): String {
        val value = optionalString(name)
            ?: throw IllegalArgumentException("$name is required.")
        if (!allowEmpty && value.isBlank()) throw IllegalArgumentException("$name must not be blank.")
        return value
    }

    private fun JsonObject.optionalInt(name: String): Int? {
        val element = raw(name) ?: return null
        if (element is JsonNull) return null
        val primitive = element as? JsonPrimitive
            ?: throw IllegalArgumentException("$name must be an integer.")
        if (primitive.isString) return primitive.content.toIntOrNull()
            ?: throw IllegalArgumentException("$name must be an integer.")
        return primitive.intOrNull ?: throw IllegalArgumentException("$name must be an integer.")
    }

    private fun JsonObject.optionalBoolean(name: String): Boolean? {
        val element = raw(name) ?: return null
        if (element is JsonNull) return null
        val primitive = element as? JsonPrimitive
            ?: throw IllegalArgumentException("$name must be a boolean.")
        if (!primitive.isString) {
            return when (primitive.content.lowercase()) {
                "true" -> true
                "false" -> false
                else -> throw IllegalArgumentException("$name must be a boolean.")
            }
        }
        return when (primitive.content.lowercase()) {
            "true" -> true
            "false" -> false
            else -> throw IllegalArgumentException("$name must be a boolean.")
        }
    }

    companion object {
        const val MAX_TOOL_RESULT_CHARS = 60_000
    }
}
