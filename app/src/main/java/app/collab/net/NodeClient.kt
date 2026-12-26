package app.collab.net

import app.collab.model.ChildProfile
import app.collab.model.ModelInfo
import app.collab.model.ModelWriteRequest
import app.collab.model.NodeDevice
import app.collab.model.NodeLimits
import app.collab.model.NodeLogEntry
import app.collab.model.NodeModel
import app.collab.model.NodeProvider
import app.collab.model.NodeSettings
import app.collab.model.NodeSettingsWriteRequest
import app.collab.model.PairRequest
import app.collab.model.PairResponse
import app.collab.model.ProfileWriteRequest
import app.collab.model.ProjectDetail
import app.collab.model.ProjectInfo
import app.collab.model.ProjectWriteRequest
import app.collab.model.WorkerAbortRequest
import app.collab.model.WorkerCreateRequest
import app.collab.model.WorkerSnapshot
import app.collab.model.WorkerSteerRequest
import java.io.IOException
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import kotlin.coroutines.coroutineContext
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.decodeFromJsonElement
import kotlinx.serialization.json.encodeToJsonElement
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.put
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener

class QrFormatException(message: String, cause: Throwable? = null) : Exception(message, cause)

internal val NodeJson: Json = Json {
    ignoreUnknownKeys = true
    isLenient = true
    encodeDefaults = true
    explicitNulls = false
    coerceInputValues = true
}

data class QrPayload(
    val origin: String,
    val code: String,
    val name: String?,
)

data class NodeConnection(
    val origin: String,
    val nodeName: String,
    val deviceId: String,
    val token: String,
)

class NodeException(
    val status: Int,
    val code: String?,
    override val message: String,
) : Exception(message)

class NodeTransportException(message: String, cause: Throwable? = null) : Exception(message, cause)

interface EventSocketHandle {
    fun close()
}

interface EventSocketListener {
    fun onOpen() {}
    fun onMessage(text: String)
    fun onFailure(error: Throwable)
    fun onClosed() {}
}

/**
 * Shared Agent Node contract client boundary. All production calls use plaintext HTTP/WS on the
 * trusted local network; the transport is intentionally not encrypted.
 */
interface NodeGateway {
    suspend fun pair(qr: QrPayload, deviceName: String): NodeConnection

    suspend fun getProjects(connection: NodeConnection): List<ProjectInfo>

    suspend fun getProjectDetails(connection: NodeConnection): List<ProjectDetail>

    suspend fun getProjectDetail(connection: NodeConnection, id: String): ProjectDetail

    suspend fun createProject(
        connection: NodeConnection,
        draft: ProjectWriteRequest,
    ): ProjectDetail

    suspend fun updateProject(
        connection: NodeConnection,
        id: String,
        draft: ProjectWriteRequest,
    ): ProjectDetail

    suspend fun deleteProject(
        connection: NodeConnection,
        id: String,
        revision: Int,
    )

    suspend fun getNodeSettings(connection: NodeConnection): NodeSettings

    suspend fun updateNodeSettings(
        connection: NodeConnection,
        request: NodeSettingsWriteRequest,
    ): NodeSettings

    suspend fun readProject(
        connection: NodeConnection,
        projectId: String,
        path: String,
        offset: Int,
        limit: Int,
    ): JsonObject

    suspend fun getModels(connection: NodeConnection): List<ModelInfo>

    suspend fun getModelDetails(connection: NodeConnection): List<NodeModel>

    suspend fun getModelDetail(connection: NodeConnection, alias: String): NodeModel

    suspend fun createModel(
        connection: NodeConnection,
        draft: ModelWriteRequest,
    ): NodeModel

    suspend fun updateModel(
        connection: NodeConnection,
        alias: String,
        draft: ModelWriteRequest,
    ): NodeModel

    suspend fun deleteModel(
        connection: NodeConnection,
        alias: String,
        revision: Int,
    )

    suspend fun getProfiles(connection: NodeConnection): List<ChildProfile>

    suspend fun createProfile(
        connection: NodeConnection,
        draft: ProfileWriteRequest,
    ): ChildProfile

    suspend fun updateProfile(
        connection: NodeConnection,
        id: String,
        draft: ProfileWriteRequest,
    ): ChildProfile

    suspend fun archiveProfile(
        connection: NodeConnection,
        id: String,
        revision: Int,
    ): ChildProfile

    suspend fun getProviders(connection: NodeConnection): List<NodeProvider>

    suspend fun setProviderKey(
        connection: NodeConnection,
        id: String,
        apiKey: String,
    ): NodeProvider

    suspend fun clearProviderKey(
        connection: NodeConnection,
        id: String,
    ): NodeProvider

    suspend fun getDevices(connection: NodeConnection): List<NodeDevice>

    suspend fun getLogs(
        connection: NodeConnection,
        limit: Int = 200,
    ): List<NodeLogEntry>

    suspend fun getWorkers(connection: NodeConnection): List<WorkerSnapshot>

    suspend fun getWorker(connection: NodeConnection, id: String): WorkerSnapshot

    suspend fun createWorker(
        connection: NodeConnection,
        request: WorkerCreateRequest,
    ): WorkerSnapshot

    suspend fun steerWorker(
        connection: NodeConnection,
        workerId: String,
        requestId: String,
        message: String,
    ): WorkerSnapshot

    suspend fun abortWorker(
        connection: NodeConnection,
        workerId: String,
        requestId: String,
    ): WorkerSnapshot

    suspend fun getEvents(
        connection: NodeConnection,
        afterSeq: Long,
        epoch: String?,
        limit: Int = 200,
    ): JsonObject

    fun openEventsSocket(
        connection: NodeConnection,
        afterSeq: Long,
        epoch: String?,
        listener: EventSocketListener,
    ): EventSocketHandle
}

object QrPayloadParser {
    private const val MAX_QR_CHARS = 8192
    private const val MAX_CODE_CHARS = 2048
    private const val MAX_NAME_CHARS = 200

    fun parse(raw: String): QrPayload {
        if (raw.length > MAX_QR_CHARS) throw QrFormatException("QR payload is too large.")
        val trimmed = raw.trim()
        val element = try {
            NodeJson.parseToJsonElement(trimmed)
        } catch (e: Exception) {
            throw QrFormatException("QR payload is not JSON.", e)
        }
        val obj = element as? JsonObject
            ?: throw QrFormatException("QR payload must be a JSON object.")
        val v = (obj["v"] as? JsonPrimitive)?.intOrNull
            ?: throw QrFormatException("QR payload is missing version.")
        if (v != 1) throw QrFormatException("Unsupported pairing QR version.")

        val originRaw = obj["origin"].strictString()
            ?: throw QrFormatException("QR payload is missing origin.")
        val origin = normalizeOrigin(originRaw)

        val code = obj["code"].strictString()?.trim().orEmpty()
        if (
            code.isEmpty() ||
            code.length > MAX_CODE_CHARS ||
            code.any { it.isWhitespace() || it.isISOControl() }
        ) {
            throw QrFormatException("QR payload has an invalid pairing code.")
        }

        val name = obj["name"].strictString()
            ?.trim()
            ?.takeIf { it.isNotEmpty() }
            ?.take(MAX_NAME_CHARS)

        return QrPayload(origin = origin, code = code, name = name)
    }

    fun normalizeOrigin(raw: String): String {
        val url = raw.trim().toHttpUrlOrNull()
            ?: throw QrFormatException("Agent Node origin is not a valid URL.")
        if (url.scheme.equals("https", ignoreCase = true)) {
            throw QrFormatException("Agent Node origin must use http://, not https://.")
        }
        if (!url.scheme.equals("http", ignoreCase = true)) {
            throw QrFormatException("Agent Node origin must use http://.")
        }
        if (url.host.isBlank()) {
            throw QrFormatException("Agent Node origin is missing a host.")
        }
        if (url.username.isNotEmpty() || url.password.isNotEmpty()) {
            throw QrFormatException("Agent Node origin must not contain credentials.")
        }
        if (url.query != null || url.fragment != null || url.encodedPath != "/") {
            throw QrFormatException("Agent Node origin must not contain a path, query or fragment.")
        }
        return url.newBuilder().encodedPath("/").build().toString().trimEnd('/')
    }

    private fun JsonElement?.strictString(): String? {
        val primitive = this as? JsonPrimitive ?: return null
        if (primitive is JsonNull || !primitive.isString) return null
        return primitive.content
    }
}

class HttpNodeClient internal constructor(
    private val clientProvider: (origin: String, webSocket: Boolean) -> OkHttpClient =
        { origin, webSocket -> buildClient(origin, webSocket) },
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
    private val json: Json = NodeJson,
    private val maxTransportAttempts: Int = 3,
    private val retryBaseDelayMs: Long = 300L,
) : NodeGateway {
    private val clientCache = ConcurrentHashMap<String, OkHttpClient>()

    override suspend fun pair(qr: QrPayload, deviceName: String): NodeConnection {
        // Re-validate the QR payload at the network boundary; never allow HTTPS or otherwise invalid origins.
        val origin = QrPayloadParser.normalizeOrigin(qr.origin)
        val client = clientFor(origin)
        val body = json.encodeToString(
            PairRequest.serializer(),
            PairRequest(code = qr.code, deviceName = deviceName.trim().ifEmpty { "Android" }),
        )
        val request = Request.Builder()
            .url("$origin/v1/pair")
            .header("Content-Type", "application/json")
            .post(body.toRequestBody(JSON_MEDIA))
            .build()
        val response = executeJson(client, request, allowEmpty = false, retryTransport = false)
        val obj = response as? JsonObject ?: throw NodeException(0, null, "Invalid pairing response.")
        val parsed = decode(PairResponse.serializer(), obj)
        if (parsed.deviceId.isBlank() || parsed.deviceToken.isBlank()) {
            throw NodeException(0, null, "Pairing response did not include a device token.")
        }
        return NodeConnection(
            origin = origin,
            nodeName = parsed.nodeName.ifBlank { qr.name ?: origin.toHttpUrl().host },
            deviceId = parsed.deviceId,
            token = parsed.deviceToken,
        )
    }

    override suspend fun getProjects(connection: NodeConnection): List<ProjectInfo> =
        getProjectDetails(connection).map { ProjectInfo(id = it.id, name = it.name) }

    override suspend fun getProjectDetails(connection: NodeConnection): List<ProjectDetail> {
        val request = authorized(connection, url(connection, "v1", "projects"))
            .get()
            .build()
        val element = executeJson(clientFor(connection), request, retryTransport = true)
        return decodeList(element, "projects", ProjectDetail.serializer())
    }

    override suspend fun getProjectDetail(connection: NodeConnection, id: String): ProjectDetail {
        val request = authorized(connection, url(connection, "v1", "projects", id))
            .get()
            .build()
        val element = executeJson(clientFor(connection), request, retryTransport = true)
        return decode(ProjectDetail.serializer(), requireElement(element, "project"))
    }

    override suspend fun createProject(
        connection: NodeConnection,
        draft: ProjectWriteRequest,
    ): ProjectDetail {
        val body = projectBody(draft, revision = null)
        val request = authorized(connection, url(connection, "v1", "projects"))
            .post(body.toString().toRequestBody(JSON_MEDIA))
            .build()
        val element = executeJson(clientFor(connection), request, retryTransport = false)
        return decode(ProjectDetail.serializer(), requireElement(element, "project"))
    }

    override suspend fun updateProject(
        connection: NodeConnection,
        id: String,
        draft: ProjectWriteRequest,
    ): ProjectDetail {
        val revision = draft.revision ?: throw IllegalArgumentException("Project revision is required")
        val body = projectBody(draft.copy(id = id), revision)
        val request = authorized(connection, url(connection, "v1", "projects", id))
            .put(body.toString().toRequestBody(JSON_MEDIA))
            .build()
        val element = executeJson(clientFor(connection), request, retryTransport = false)
        return decode(ProjectDetail.serializer(), requireElement(element, "project"))
    }

    override suspend fun deleteProject(
        connection: NodeConnection,
        id: String,
        revision: Int,
    ) {
        val request = revisionDeleteRequest(connection, listOf("v1", "projects", id), revision)
        executeJson(clientFor(connection), request, retryTransport = false)
    }

    override suspend fun getNodeSettings(connection: NodeConnection): NodeSettings {
        val request = authorized(connection, url(connection, "v1", "node")).get().build()
        val element = executeJson(clientFor(connection), request, retryTransport = true)
        return decode(NodeSettings.serializer(), requireElement(element, "node settings"))
    }

    override suspend fun updateNodeSettings(
        connection: NodeConnection,
        request: NodeSettingsWriteRequest,
    ): NodeSettings {
        val body = buildJsonObject {
            put("nodeName", request.nodeName)
            put("publicOrigin", request.publicOrigin)
            put("limits", json.encodeToJsonElement(NodeLimits.serializer(), request.limits))
            put("revision", request.revision)
        }
        val httpRequest = authorized(connection, url(connection, "v1", "node"))
            .put(body.toString().toRequestBody(JSON_MEDIA))
            .build()
        val element = executeJson(clientFor(connection), httpRequest, retryTransport = false)
        return decode(NodeSettings.serializer(), requireElement(element, "node settings"))
    }

    override suspend fun readProject(
        connection: NodeConnection,
        projectId: String,
        path: String,
        offset: Int,
        limit: Int,
    ): JsonObject {
        val body = buildJsonObject {
            put("projectId", projectId)
            put("path", path)
            put("offset", offset)
            put("limit", limit)
        }
        val request = authorized(connection, url(connection, "v1", "projects", "read"))
            .post(body.toString().toRequestBody(JSON_MEDIA))
            .build()
        val element = executeJson(clientFor(connection), request, retryTransport = true)
        return element as? JsonObject
            ?: throw NodeException(0, null, "Invalid project read response.")
    }

    override suspend fun getModels(connection: NodeConnection): List<ModelInfo> =
        getModelDetails(connection).map { model ->
            ModelInfo(
                alias = model.alias,
                name = model.name,
                provider = model.provider,
                modelId = model.modelId,
                efforts = model.efforts,
                defaultEffort = model.defaultEffort.ifBlank { null },
            )
        }

    override suspend fun getModelDetails(connection: NodeConnection): List<NodeModel> {
        val request = authorized(connection, url(connection, "v1", "models")).get().build()
        val element = executeJson(clientFor(connection), request, retryTransport = true)
        return decodeList(element, "models", NodeModel.serializer())
    }

    override suspend fun getModelDetail(connection: NodeConnection, alias: String): NodeModel {
        val request = authorized(connection, url(connection, "v1", "models", alias))
            .get()
            .build()
        val element = executeJson(clientFor(connection), request, retryTransport = true)
        return decode(NodeModel.serializer(), requireElement(element, "model"))
    }

    override suspend fun createModel(
        connection: NodeConnection,
        draft: ModelWriteRequest,
    ): NodeModel {
        val body = modelBody(draft, revision = null)
        val request = authorized(connection, url(connection, "v1", "models"))
            .post(body.toString().toRequestBody(JSON_MEDIA))
            .build()
        val element = executeJson(clientFor(connection), request, retryTransport = false)
        return decode(NodeModel.serializer(), requireElement(element, "model"))
    }

    override suspend fun updateModel(
        connection: NodeConnection,
        alias: String,
        draft: ModelWriteRequest,
    ): NodeModel {
        val revision = draft.revision ?: throw IllegalArgumentException("Model revision is required")
        val body = modelBody(draft.copy(alias = alias), revision)
        val request = authorized(connection, url(connection, "v1", "models", alias))
            .put(body.toString().toRequestBody(JSON_MEDIA))
            .build()
        val element = executeJson(clientFor(connection), request, retryTransport = false)
        return decode(NodeModel.serializer(), requireElement(element, "model"))
    }

    override suspend fun deleteModel(
        connection: NodeConnection,
        alias: String,
        revision: Int,
    ) {
        val request = revisionDeleteRequest(connection, listOf("v1", "models", alias), revision)
        executeJson(clientFor(connection), request, retryTransport = false)
    }

    override suspend fun getProfiles(connection: NodeConnection): List<ChildProfile> {
        val request = authorized(connection, url(connection, "v1", "profiles")).get().build()
        val element = executeJson(clientFor(connection), request, retryTransport = true)
        return decodeList(element, "profiles", ChildProfile.serializer())
    }

    override suspend fun createProfile(
        connection: NodeConnection,
        draft: ProfileWriteRequest,
    ): ChildProfile {
        val body = profileBody(draft, id = draft.id?.takeIf { it.isNotBlank() }, revision = null)
        val request = authorized(connection, url(connection, "v1", "profiles"))
            .post(body.toString().toRequestBody(JSON_MEDIA))
            .build()
        val element = executeJson(clientFor(connection), request, retryTransport = false)
        return decodeProfile(element)
    }

    override suspend fun updateProfile(
        connection: NodeConnection,
        id: String,
        draft: ProfileWriteRequest,
    ): ChildProfile {
        val revision = draft.revision ?: throw IllegalArgumentException("Profile revision is required")
        val body = profileBody(draft, id = id, revision = revision)
        val request = authorized(connection, url(connection, "v1", "profiles", id))
            .put(body.toString().toRequestBody(JSON_MEDIA))
            .build()
        val element = executeJson(clientFor(connection), request, retryTransport = false)
        return decodeProfile(element)
    }

    override suspend fun archiveProfile(
        connection: NodeConnection,
        id: String,
        revision: Int,
    ): ChildProfile {
        val body = buildJsonObject { put("revision", revision) }
        val target = url(connection, "v1", "profiles", id).newBuilder()
            .addQueryParameter("revision", revision.toString())
            .build()
        val request = authorized(connection, target)
            .delete(body.toString().toRequestBody(JSON_MEDIA))
            .build()
        val element = executeJson(clientFor(connection), request, retryTransport = false)
        return decodeProfile(element)
    }

    override suspend fun getProviders(connection: NodeConnection): List<NodeProvider> {
        val request = authorized(connection, url(connection, "v1", "providers")).get().build()
        val element = executeJson(clientFor(connection), request, retryTransport = true)
        return decodeList(element, "providers", NodeProvider.serializer())
    }

    override suspend fun setProviderKey(
        connection: NodeConnection,
        id: String,
        apiKey: String,
    ): NodeProvider {
        val body = buildJsonObject { put("apiKey", apiKey) }
        val request = authorized(connection, url(connection, "v1", "providers", id, "key"))
            .put(body.toString().toRequestBody(JSON_MEDIA))
            .build()
        val element = executeJson(clientFor(connection), request, retryTransport = false)
        return decode(NodeProvider.serializer(), requireElement(element, "provider"))
    }

    override suspend fun clearProviderKey(
        connection: NodeConnection,
        id: String,
    ): NodeProvider {
        val request = authorized(connection, url(connection, "v1", "providers", id, "key"))
            .delete()
            .build()
        val element = executeJson(clientFor(connection), request, retryTransport = false)
        return decode(NodeProvider.serializer(), requireElement(element, "provider"))
    }

    override suspend fun getDevices(connection: NodeConnection): List<NodeDevice> {
        val request = authorized(connection, url(connection, "v1", "devices")).get().build()
        val element = executeJson(clientFor(connection), request, retryTransport = true)
        return decodeList(element, "devices", NodeDevice.serializer())
    }

    override suspend fun getLogs(
        connection: NodeConnection,
        limit: Int,
    ): List<NodeLogEntry> {
        val target = url(connection, "v1", "logs").newBuilder()
            .addQueryParameter("limit", limit.toString())
            .build()
        val request = authorized(connection, target).get().build()
        val element = executeJson(clientFor(connection), request, retryTransport = true)
        return decodeList(element, "logs", NodeLogEntry.serializer())
    }

    override suspend fun getWorkers(connection: NodeConnection): List<WorkerSnapshot> {
        val request = authorized(connection, url(connection, "v1", "workers")).get().build()
        val element = executeJson(clientFor(connection), request, retryTransport = true)
        return decodeList(element, "workers", WorkerSnapshot.serializer())
    }

    override suspend fun getWorker(connection: NodeConnection, id: String): WorkerSnapshot {
        val request = authorized(connection, url(connection, "v1", "workers", id)).get().build()
        val element = executeJson(clientFor(connection), request, retryTransport = true)
        return decodeWorker(element)
    }

    override suspend fun createWorker(
        connection: NodeConnection,
        request: WorkerCreateRequest,
    ): WorkerSnapshot {
        val body = buildJsonObject {
            put("requestId", request.requestId)
            put("projectId", request.projectId)
            put("profileId", request.profileId)
            request.modelAlias?.takeIf { it.isNotBlank() }?.let { put("modelAlias", it) }
            request.effort?.takeIf { it.isNotBlank() }?.let { put("effort", it) }
            put("brief", request.brief)
        }
        val httpRequest = authorized(connection, url(connection, "v1", "workers"))
            .post(body.toString().toRequestBody(JSON_MEDIA))
            .build()
        val element = executeJson(clientFor(connection), httpRequest, retryTransport = true)
        return decodeWorker(element)
    }

    override suspend fun steerWorker(
        connection: NodeConnection,
        workerId: String,
        requestId: String,
        message: String,
    ): WorkerSnapshot {
        val body = json.encodeToString(
            WorkerSteerRequest.serializer(),
            WorkerSteerRequest(requestId = requestId, message = message),
        )
        val request = authorized(connection, url(connection, "v1", "workers", workerId, "steer"))
            .post(body.toRequestBody(JSON_MEDIA))
            .build()
        val element = executeJson(clientFor(connection), request, retryTransport = true)
        return decodeWorker(element)
    }

    override suspend fun abortWorker(
        connection: NodeConnection,
        workerId: String,
        requestId: String,
    ): WorkerSnapshot {
        val body = json.encodeToString(
            WorkerAbortRequest.serializer(),
            WorkerAbortRequest(requestId = requestId),
        )
        val request = authorized(connection, url(connection, "v1", "workers", workerId, "abort"))
            .post(body.toRequestBody(JSON_MEDIA))
            .build()
        val element = executeJson(clientFor(connection), request, retryTransport = true)
        return decodeWorker(element)
    }

    override suspend fun getEvents(
        connection: NodeConnection,
        afterSeq: Long,
        epoch: String?,
        limit: Int,
    ): JsonObject {
        val target = url(connection, "v1", "events").newBuilder()
            .addQueryParameter("after", afterSeq.toString())
            .addQueryParameter("limit", limit.toString())
            .apply { if (!epoch.isNullOrBlank()) addQueryParameter("epoch", epoch) }
            .build()
        val request = authorized(connection, target).get().build()
        val element = executeJson(clientFor(connection), request, retryTransport = true)
        return when (element) {
            is JsonObject -> element
            is JsonArray -> buildJsonObject { put("events", element) }
            else -> throw NodeException(0, null, "Invalid events response.")
        }
    }

    override fun openEventsSocket(
        connection: NodeConnection,
        afterSeq: Long,
        epoch: String?,
        listener: EventSocketListener,
    ): EventSocketHandle {
        // OkHttp upgrades a plaintext http:// URL via a WebSocket handshake (ws:// on the wire);
        // HttpUrl only accepts http/https schemes and never wss here.
        val wsUrl = originUrl(connection).newBuilder()
            .addPathSegments("v1/ws")
            .addQueryParameter("after", afterSeq.toString())
            .apply { if (!epoch.isNullOrBlank()) addQueryParameter("epoch", epoch) }
            .build()
        val request = authorized(connection, wsUrl).get().build()
        val webSocket = clientFor(connection, webSocket = true).newWebSocket(
            request,
            object : WebSocketListener() {
                override fun onOpen(webSocket: WebSocket, response: Response) {
                    listener.onOpen()
                }

                override fun onMessage(webSocket: WebSocket, text: String) {
                    listener.onMessage(text)
                }

                override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
                    webSocket.close(code, reason)
                }

                override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
                    listener.onClosed()
                }

                override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                    listener.onFailure(t)
                }
            },
        )
        return object : EventSocketHandle {
            override fun close() {
                runCatching { webSocket.close(1000, null) }
            }
        }
    }

    private fun clientFor(connection: NodeConnection, webSocket: Boolean = false): OkHttpClient =
        clientFor(connection.origin, webSocket)

    private fun clientFor(origin: String, webSocket: Boolean = false): OkHttpClient {
        val key = "$origin|ws=$webSocket"
        return clientCache.getOrPut(key) { clientProvider(origin, webSocket) }
    }

    private fun originUrl(connection: NodeConnection): HttpUrl =
        QrPayloadParser.normalizeOrigin(connection.origin).toHttpUrl()

    private fun url(connection: NodeConnection, vararg segments: String): HttpUrl {
        val builder = originUrl(connection).newBuilder()
        for (segment in segments) builder.addPathSegment(segment)
        return builder.build()
    }

    private fun authorized(connection: NodeConnection, url: HttpUrl): Request.Builder =
        Request.Builder()
            .url(url)
            .header("Authorization", "Bearer ${connection.token}")

    private suspend fun executeJson(
        client: OkHttpClient,
        request: Request,
        allowEmpty: Boolean = false,
        retryTransport: Boolean = false,
    ): JsonElement? {
        var attempt = 0
        while (true) {
            attempt++
            try {
                val text = withContext(ioDispatcher) {
                    coroutineContext.ensureActive()
                    val call = client.newCall(request)
                    val handle = coroutineContext[Job]?.invokeOnCompletion { cause ->
                        if (cause != null) call.cancel()
                    }
                    try {
                        call.execute().use { response ->
                            coroutineContext.ensureActive()
                            val bodyText = response.body?.string().orEmpty()
                            if (!response.isSuccessful) {
                                throw parseNodeError(response.code, bodyText)
                            }
                            bodyText
                        }
                    } catch (e: IOException) {
                        coroutineContext.ensureActive()
                        throw e
                    } finally {
                        handle?.dispose()
                    }
                }
                if (text.isBlank()) {
                    if (allowEmpty) return null
                    throw NodeException(0, null, "Agent Node returned an empty response.")
                }
                return try {
                    json.parseToJsonElement(text)
                } catch (e: Exception) {
                    throw NodeException(0, null, "Agent Node returned invalid JSON.",)
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: NodeException) {
                throw e
            } catch (e: IOException) {
                coroutineContext.ensureActive()
                if (!retryTransport || attempt >= maxTransportAttempts) {
                    throw NodeTransportException(
                        "Agent Node connection failed: ${e.message ?: e.javaClass.simpleName}",
                        e,
                    )
                }
                delay(retryBaseDelayMs * attempt)
            }
        }
    }

    private fun parseNodeError(status: Int, body: String): NodeException {
        val parsed = runCatching { json.parseToJsonElement(body) as? JsonObject }.getOrNull()
        val error = parsed?.get("error") as? JsonObject
        val code = (error?.get("code") as? JsonPrimitive)?.takeIf { it.isString }?.content
        val message = (error?.get("message") as? JsonPrimitive)?.takeIf { it.isString }?.content
            ?: body.trim().take(300).ifBlank { "HTTP $status" }
        return NodeException(status, code, message)
    }

    private fun projectBody(
        draft: ProjectWriteRequest,
        revision: Int?,
    ): JsonObject = buildJsonObject {
        draft.id?.trim()?.takeIf { it.isNotEmpty() }?.let { put("id", it) }
        put("name", draft.name)
        put("root", draft.root)
        put("maxWorkers", draft.maxWorkers)
        if (revision != null) put("revision", revision)
    }

    private fun modelBody(
        draft: ModelWriteRequest,
        revision: Int?,
    ): JsonObject = buildJsonObject {
        draft.alias?.trim()?.takeIf { it.isNotEmpty() }?.let { put("alias", it) }
        put("name", draft.name)
        put("provider", draft.provider)
        put("modelId", draft.modelId)
        put("efforts", JsonArray(draft.efforts.map { JsonPrimitive(it) }))
        put("defaultEffort", draft.defaultEffort)
        if (revision != null) put("revision", revision)
    }

    private fun revisionDeleteRequest(
        connection: NodeConnection,
        segments: List<String>,
        revision: Int,
    ): Request {
        val target = url(connection, *segments.toTypedArray()).newBuilder()
            .addQueryParameter("revision", revision.toString())
            .build()
        val body = buildJsonObject { put("revision", revision) }
        return authorized(connection, target)
            .delete(body.toString().toRequestBody(JSON_MEDIA))
            .build()
    }

    private fun requireElement(element: JsonElement?, what: String): JsonElement =
        element ?: throw NodeException(0, null, "Invalid $what response.")

    private fun profileBody(
        draft: ProfileWriteRequest,
        id: String?,
        revision: Int?,
    ): JsonObject = buildJsonObject {
        if (!id.isNullOrBlank()) put("id", id)
        draft.slug?.takeIf { it.isNotBlank() }?.let { put("slug", it) }
        put("name", draft.name)
        put("intendedUse", draft.intendedUse)
        put("prompt", draft.prompt)
        put("modelAlias", draft.modelAlias)
        put("effort", draft.effort)
        if (revision != null) put("revision", revision)
    }

    private fun decodeProfile(element: JsonElement?): ChildProfile {
        val obj = element as? JsonObject
            ?: throw NodeException(0, null, "Invalid profile response.")
        val payload = (obj["profile"] as? JsonObject) ?: obj
        return decode(ChildProfile.serializer(), payload)
    }

    private fun decodeWorker(element: JsonElement?): WorkerSnapshot {
        val obj = element as? JsonObject
            ?: throw NodeException(0, null, "Invalid worker response.")
        val payload = (obj["worker"] as? JsonObject) ?: obj
        return decode(WorkerSnapshot.serializer(), payload)
    }

    private fun <T> decodeList(
        element: JsonElement?,
        key: String,
        serializer: kotlinx.serialization.KSerializer<T>,
    ): List<T> {
        val array = when (element) {
            is JsonArray -> element
            is JsonObject -> (element[key] as? JsonArray)
                ?: (element["items"] as? JsonArray)
                ?: throw NodeException(0, null, "Response is missing '$key'.")
            else -> throw NodeException(0, null, "Invalid list response.")
        }
        return array.map { decode(serializer, it) }
    }

    private fun <T> decode(
        serializer: kotlinx.serialization.KSerializer<T>,
        element: JsonElement,
    ): T {
        return try {
            json.decodeFromJsonElement(serializer, element)
        } catch (e: Exception) {
            throw NodeException(0, null, "Agent Node response did not match the contract.")
        }
    }

    companion object {
        private val JSON_MEDIA = "application/json; charset=utf-8".toMediaType()

        val DefaultJson: Json = NodeJson

        fun create(): HttpNodeClient = HttpNodeClient()

        internal fun buildClient(
            origin: String,
            webSocket: Boolean = false,
        ): OkHttpClient {
            // Validate the exact plaintext HTTP origin before building any cleartext client.
            QrPayloadParser.normalizeOrigin(origin).toHttpUrl()
            val builder = OkHttpClient.Builder()
                .connectTimeout(15, TimeUnit.SECONDS)
                .writeTimeout(30, TimeUnit.SECONDS)
            if (webSocket) {
                // The Agent Node pings every 30s; never apply a 30s read timeout to an idle socket.
                // A 15s client ping keeps the connection alive in both directions and callTimeout=0
                // allows the long-lived socket to survive beyond HTTP request lifetimes.
                builder
                    .readTimeout(0, TimeUnit.MILLISECONDS)
                    .pingInterval(15, TimeUnit.SECONDS)
                    .callTimeout(0, TimeUnit.MILLISECONDS)
            } else {
                builder
                    .readTimeout(30, TimeUnit.SECONDS)
                    .callTimeout(60, TimeUnit.SECONDS)
            }
            return builder.build()
        }
    }
}
