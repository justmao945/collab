package app.collab.director

import app.collab.data.ChatStore
import app.collab.data.DocumentConflictException
import app.collab.data.DocumentNotFoundException
import app.collab.data.DocumentStore
import app.collab.data.NodeDataStore
import app.collab.data.SettingsStore
import app.collab.data.TodoStore
import app.collab.data.mergeMutationWorker
import app.collab.model.ChildProfile
import app.collab.model.DocumentSaveResult
import app.collab.model.KimiApiException
import app.collab.model.KimiHttpException
import app.collab.model.KimiSchemaException
import app.collab.model.KimiTransportException
import app.collab.model.ModelToolCall
import app.collab.model.ProfileWriteRequest
import app.collab.model.ToolSpec
import app.collab.model.WorkerCreateRequest
import app.collab.model.WorkerSnapshot
import app.collab.net.NodeConnection
import app.collab.net.NodeException
import app.collab.net.NodeGateway
import app.collab.net.NodeTransportException
import app.collab.net.KimiGateway
import kotlin.coroutines.coroutineContext
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.ensureActive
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

private class MissingApiKeyException : Exception("No Kimi Code API key is saved.")
private class MissingPairingException : Exception("No Agent Node is paired.")

/**
 * Strict allowlisted native Director tools. Every result is a JSON object string; failures are
 * JSON error objects rather than process exceptions. No bash, eval, arbitrary file paths, or
 * device control tools exist here.
 */
class DirectorTools(
    private val todos: TodoStore,
    private val documents: DocumentStore,
    private val settings: SettingsStore,
    private val cache: NodeDataStore,
    private val gateway: NodeGateway,
    private val kimi: KimiGateway,
    private val chat: ChatStore,
    private val clock: () -> Long = System::currentTimeMillis,
    private val cancelConfirmation: TaskCancelConfirmation = DeclineTaskCancelConfirmation,
) {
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
        "document_list",
        "document_read",
        "document_write",
        "document_edit",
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
            description = "Search the web through the fixed Kimi Code search endpoint.",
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
            description = "Fetch a web page as Markdown through the fixed Kimi Code fetch endpoint. No direct fallback.",
            parameters = objectSchema(
                properties = buildJsonObject {
                    put("url", stringProp("http(s) URL to fetch (max 2048 chars)."))
                },
                required = listOf("url"),
            ),
        ),
        ToolSpec(
            name = "document_list",
            description = "List the app-owned collaborative documents.",
            parameters = objectSchema(buildJsonObject {}, emptyList()),
        ),
        ToolSpec(
            name = "document_read",
            description = "Read a bounded character range of a document.",
            parameters = objectSchema(
                properties = buildJsonObject {
                    put("id", stringProp("Document id."))
                    put("offset", integerProp("Character offset, default 0."))
                    put("limit", integerProp("Characters to read, 1..16000, default 8000."))
                },
                required = listOf("id"),
            ),
        ),
        ToolSpec(
            name = "document_write",
            description = "Create a document, or replace an existing document using expectedVersion.",
            parameters = objectSchema(
                properties = buildJsonObject {
                    put("id", stringProp("Existing document id for updates."))
                    put("title", stringProp("Title (required for create)."))
                    put("content", stringProp("Full document Markdown content."))
                    put("expectedVersion", integerProp("Current version (required for update)."))
                },
                required = listOf("content"),
            ),
        ),
        ToolSpec(
            name = "document_edit",
            description = "Literal find/replace edit of a document with version conflict protection.",
            parameters = objectSchema(
                properties = buildJsonObject {
                    put("id", stringProp("Document id."))
                    put("expectedVersion", integerProp("Current version."))
                    put("find", stringProp("Literal text to find."))
                    put("replace", stringProp("Replacement text."))
                    put("replaceAll", booleanProp("Replace every occurrence; default false."))
                },
                required = listOf("id", "expectedVersion", "find", "replace"),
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
                "document_list" -> documentListTool()
                "document_read" -> documentReadTool(args)
                "document_write" -> documentWriteTool(args)
                "document_edit" -> documentEditTool(args)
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
        } catch (e: DocumentConflictException) {
            error(
                "version_conflict",
                "Document changed; expected another version.",
                currentVersion = e.currentVersion,
            )
        } catch (e: DocumentNotFoundException) {
            error("not_found", "Document not found.")
        } catch (e: MissingApiKeyException) {
            error("missing_api_key", e.message.orEmpty())
        } catch (e: MissingPairingException) {
            error("not_paired", e.message.orEmpty())
        } catch (e: KimiHttpException) {
            error("kimi_http_${e.status}", e.message ?: "Kimi HTTP error")
        } catch (e: KimiTransportException) {
            error("kimi_transport_error", e.message ?: "Kimi transport error")
        } catch (e: KimiApiException) {
            error("kimi_error", e.message ?: "Kimi error")
        } catch (e: KimiSchemaException) {
            error("kimi_error", e.message ?: "Kimi schema error")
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

    private suspend fun todoTool(args: JsonObject): String {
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
        return kimi.webSearch(apiKey(), query, count, needContent)
    }

    private suspend fun fetchTool(args: JsonObject): String {
        val url = args.requireString("url").trim()
        require(url.length <= 2048) { "URL is too long." }
        require(url.startsWith("https://") || url.startsWith("http://")) {
            "Only http(s) URLs can be fetched."
        }
        return kimi.fetch(apiKey(), url)
    }

    private suspend fun documentListTool(): String = buildJsonObject {
        put(
            "documents",
            buildJsonArray {
                for (doc in documents.list()) {
                    add(
                        buildJsonObject {
                            put("id", doc.id)
                            put("title", doc.title)
                            put("version", doc.version)
                            put("createdAt", doc.createdAt)
                            put("updatedAt", doc.updatedAt)
                        },
                    )
                }
            },
        )
    }.toString()

    private suspend fun documentReadTool(args: JsonObject): String {
        val id = args.requireString("id")
        val offset = (args.optionalInt("offset") ?: 0).coerceAtLeast(0)
        val limit = (args.optionalInt("limit") ?: DocumentStore.READ_DEFAULT_LIMIT)
            .coerceIn(1, DocumentStore.READ_MAX_LIMIT)
        val doc = documents.get(id) ?: return error("not_found", "Document not found.")
        val start = offset.coerceAtMost(doc.content.length)
        val end = (start + limit).coerceAtMost(doc.content.length)
        return buildJsonObject {
            put("id", doc.id)
            put("title", doc.title)
            put("version", doc.version)
            put("offset", start)
            put("limit", limit)
            put("totalLength", doc.content.length)
            put("content", doc.content.substring(start, end))
            put("truncated", end < doc.content.length)
        }.toString()
    }

    private suspend fun documentWriteTool(args: JsonObject): String {
        val id = args.optionalString("id")?.trim()?.takeIf { it.isNotEmpty() }
        val content = args.requireString("content", allowEmpty = true)
        if (id == null) {
            val title = args.optionalString("title")?.trim().orEmpty()
            require(title.isNotEmpty()) { "Title is required when creating a document." }
            val created = documents.create(title, content)
            return buildJsonObject { put("document", documentMeta(created)) }.toString()
        }
        val expectedVersion = args.optionalInt("expectedVersion")
            ?: throw IllegalArgumentException("expectedVersion is required when updating a document.")
        val existing = documents.get(id) ?: return error("not_found", "Document not found.")
        val title = args.optionalString("title")?.trim()?.takeIf { it.isNotEmpty() } ?: existing.title
        val updated = documents.update(id, title, content, expectedVersion)
        return buildJsonObject {
            put("document", documentMeta(updated))
            put("previousVersion", expectedVersion)
        }.toString()
    }

    private suspend fun documentEditTool(args: JsonObject): String {
        val id = args.requireString("id")
        val expectedVersion = args.optionalInt("expectedVersion")
            ?: throw IllegalArgumentException("expectedVersion is required.")
        val find = args.requireString("find", allowEmpty = false)
        require(find.isNotEmpty()) { "find must not be empty." }
        val replace = args.requireString("replace", allowEmpty = true)
        val replaceAll = args.optionalBoolean("replaceAll") ?: false
        val existing = documents.get(id) ?: return error("not_found", "Document not found.")
        if (existing.version != expectedVersion) {
            return error(
                "version_conflict",
                "Document changed; expected another version.",
                currentVersion = existing.version,
            )
        }
        val occurrences = countOccurrences(existing.content, find)
        if (occurrences == 0) {
            return error("no_match", "find text was not present in the document.")
        }
        if (!replaceAll && occurrences > 1) {
            return error(
                code = "multiple_matches",
                message = "find text matched $occurrences times; set replaceAll=true to replace every occurrence.",
                matches = occurrences,
            )
        }
        val updatedContent = if (replaceAll) {
            existing.content.replace(find, replace)
        } else {
            val index = existing.content.indexOf(find)
            existing.content.substring(0, index) + replace +
                existing.content.substring(index + find.length)
        }
        val updated = documents.update(id, existing.title, updatedContent, expectedVersion)
        return buildJsonObject {
            put("document", documentMeta(updated))
            put("replacements", if (replaceAll) occurrences else 1)
        }.toString()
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
    ): String {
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
    ): String {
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

    private suspend fun apiKey(): String =
        settings.readApiKey()?.takeIf { it.isNotBlank() } ?: throw MissingApiKeyException()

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

    private fun documentMeta(doc: app.collab.db.DocumentEntity): JsonObject = buildJsonObject {
        put("id", doc.id)
        put("title", doc.title)
        put("version", doc.version)
        put("createdAt", doc.createdAt)
        put("updatedAt", doc.updatedAt)
    }

    private fun profileJson(profile: ChildProfile): JsonObject {
        @Suppress("UNCHECKED_CAST")
        val serializer = ChildProfile.serializer() as KSerializer<ChildProfile>
        return json.encodeToJsonElement(serializer, profile) as JsonObject
    }

    private fun workerJson(worker: WorkerSnapshot): String =
        json.encodeToString(WorkerSnapshot.serializer(), worker)

    private fun error(
        code: String,
        message: String,
        currentVersion: Int? = null,
        matches: Int? = null,
    ): String =
        buildJsonObject {
            put(
                "error",
                buildJsonObject {
                    put("code", code)
                    put("message", message.take(600))
                    if (currentVersion != null) put("currentVersion", currentVersion)
                    if (matches != null) put("matches", matches)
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

    private fun countOccurrences(text: String, needle: String): Int {
        if (needle.isEmpty()) return 0
        var count = 0
        var index = 0
        while (true) {
            val found = text.indexOf(needle, index)
            if (found < 0) break
            count++
            index = found + needle.length
        }
        return count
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
