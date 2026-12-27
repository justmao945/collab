package app.collab.net

import app.collab.model.NodeAgent
import app.collab.model.NodeAgentDetail
import app.collab.model.NodeInfo
import app.collab.model.NodeProvider
import app.collab.model.PairRequest
import app.collab.model.PairResponse
import app.collab.model.ProjectInfo
import app.collab.model.WorkerAbortRequest
import app.collab.model.WorkerCreateRequest
import app.collab.model.WorkerSteerRequest
import app.collab.model.WorkerSummary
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
import kotlinx.serialization.KSerializer
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.decodeFromJsonElement
import kotlinx.serialization.json.put
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody

class HttpNodeClient internal constructor(
    private val clientProvider: (String) -> OkHttpClient = { origin -> buildClient(origin) },
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
    private val json: Json = NodeJson,
    private val maxTransportAttempts: Int = 3,
    private val retryBaseDelayMs: Long = 300L,
) : NodeGateway {
    private val clientCache = ConcurrentHashMap<String, OkHttpClient>()

    override suspend fun pair(qr: QrPayload, deviceName: String): NodeConnection {
        val origin = QrPayloadParser.normalizeOrigin(qr.origin)
        val body = json.encodeToString(
            PairRequest.serializer(),
            PairRequest(
                nodeId = qr.nodeId,
                code = qr.code,
                deviceName = deviceName.trim().ifEmpty { "Android" },
            ),
        )
        val request = Request.Builder()
            .url("$origin/v1/pair")
            .header("Content-Type", "application/json")
            .post(body.toRequestBody(JSON_MEDIA))
            .build()
        val element = executeJson(clientFor(origin), request, retryTransport = false)
        val obj = element as? JsonObject ?: throw NodeException(0, null, "Invalid pairing response.")
        val parsed = decode(PairResponse.serializer(), obj)
        if (parsed.nodeId.isBlank() || parsed.nodeId != qr.nodeId) {
            throw NodeException(0, "node_identity_mismatch", "Pairing response nodeId does not match the QR.")
        }
        if (parsed.nodeName.isBlank() || parsed.deviceId.isBlank() || parsed.deviceToken.isBlank()) {
            throw NodeException(0, null, "Pairing response is missing required fields.")
        }
        return NodeConnection(
            nodeId = parsed.nodeId,
            origin = origin,
            nodeName = parsed.nodeName,
            deviceId = parsed.deviceId,
            token = parsed.deviceToken,
        )
    }

    override suspend fun getNode(connection: NodeConnection): NodeInfo {
        val request = authorized(connection, url(connection, "v1", "node")).get().build()
        val element = executeJson(clientFor(connection), request, retryTransport = true)
        return decode(NodeInfo.serializer(), requireObject(element, "node"))
    }

    override suspend fun getProjects(connection: NodeConnection): List<ProjectInfo> {
        val request = authorized(connection, url(connection, "v1", "projects")).get().build()
        val element = executeJson(clientFor(connection), request, retryTransport = true)
        return decodeList(element, "projects", ProjectInfo.serializer())
    }

    override suspend fun getAgents(connection: NodeConnection): List<NodeAgent> {
        val request = authorized(connection, url(connection, "v1", "agents")).get().build()
        val element = executeJson(clientFor(connection), request, retryTransport = true)
        return decodeList(element, "agents", NodeAgent.serializer())
    }

    override suspend fun getAgent(connection: NodeConnection, id: String): NodeAgentDetail {
        val request = authorized(connection, url(connection, "v1", "agents", id)).get().build()
        val element = executeJson(clientFor(connection), request, retryTransport = true)
        val detail = decode(NodeAgentDetail.serializer(), requireObject(element, "agent"))
        if (detail.id != id) {
            throw NodeException(0, null, "Agent detail id did not match the requested agent.")
        }
        return detail
    }

    override suspend fun getProviders(connection: NodeConnection): List<NodeProvider> {
        val request = authorized(connection, url(connection, "v1", "providers")).get().build()
        val element = executeJson(clientFor(connection), request, retryTransport = true)
        return decodeList(element, "providers", NodeProvider.serializer())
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
        return element as? JsonObject ?: throw NodeException(0, null, "Invalid project read response.")
    }

    override suspend fun getWorkers(
        connection: NodeConnection,
        activeOnly: Boolean,
        after: String?,
        limit: Int,
    ): WorkerPage {
        val target = url(connection, "v1", "workers").newBuilder()
            .addQueryParameter("limit", limit.coerceIn(1, 200).toString())
            .apply { if (activeOnly) addQueryParameter("active", "true") }
            .apply { after?.trim()?.takeIf { it.isNotEmpty() }?.let { addQueryParameter("after", it) } }
            .build()
        val request = authorized(connection, target).get().build()
        val element = executeJson(clientFor(connection), request, retryTransport = true)
        val obj = element as? JsonObject ?: throw NodeException(0, null, "Invalid workers response.")
        val workers = decodeArray(obj["workers"], "workers", WorkerSummary.serializer())
        val next = (obj["nextCursor"] as? JsonPrimitive)
            ?.takeIf { it.isString }?.content.orEmpty()
        return WorkerPage(workers = workers, nextCursor = next)
    }

    override suspend fun getWorker(connection: NodeConnection, id: String): WorkerSummary {
        val request = authorized(connection, url(connection, "v1", "workers", id)).get().build()
        val element = executeJson(clientFor(connection), request, retryTransport = true)
        return decode(WorkerSummary.serializer(), requireObject(element, "worker"))
    }

    override suspend fun createWorker(
        connection: NodeConnection,
        request: WorkerCreateRequest,
    ): WorkerSummary {
        // Exact latest body: requestId, projectId, profileId, brief. No model/effort overrides.
        val body = json.encodeToString(WorkerCreateRequest.serializer(), request)
        val httpRequest = authorized(connection, url(connection, "v1", "workers"))
            .post(body.toRequestBody(JSON_MEDIA))
            .build()
        val element = executeJson(clientFor(connection), httpRequest, retryTransport = true)
        return decode(WorkerSummary.serializer(), requireObject(element, "worker"))
    }

    override suspend fun steerWorker(
        connection: NodeConnection,
        workerId: String,
        requestId: String,
        message: String,
    ): WorkerSummary {
        val body = json.encodeToString(
            WorkerSteerRequest.serializer(),
            WorkerSteerRequest(requestId = requestId, message = message),
        )
        val request = authorized(connection, url(connection, "v1", "workers", workerId, "steer"))
            .post(body.toRequestBody(JSON_MEDIA))
            .build()
        val element = executeJson(clientFor(connection), request, retryTransport = true)
        return decode(WorkerSummary.serializer(), requireObject(element, "worker"))
    }

    override suspend fun abortWorker(
        connection: NodeConnection,
        workerId: String,
        requestId: String,
    ): WorkerSummary {
        val body = json.encodeToString(
            WorkerAbortRequest.serializer(),
            WorkerAbortRequest(requestId = requestId),
        )
        val request = authorized(connection, url(connection, "v1", "workers", workerId, "abort"))
            .post(body.toRequestBody(JSON_MEDIA))
            .build()
        val element = executeJson(clientFor(connection), request, retryTransport = true)
        return decode(WorkerSummary.serializer(), requireObject(element, "worker"))
    }

    private fun clientFor(connection: NodeConnection): OkHttpClient = clientFor(connection.origin)

    private fun clientFor(origin: String): OkHttpClient =
        clientCache.getOrPut(origin) { clientProvider(origin) }

    private fun url(connection: NodeConnection, vararg segments: String): HttpUrl {
        val builder = QrPayloadParser.normalizeOrigin(connection.origin).toHttpUrl().newBuilder()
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
        retryTransport: Boolean = false,
    ): JsonElement {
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
                    throw NodeException(0, null, "Agent Node returned an empty response.")
                }
                return try {
                    json.parseToJsonElement(text)
                } catch (_: Exception) {
                    throw NodeException(0, null, "Agent Node returned invalid JSON.")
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

    private fun requireObject(element: JsonElement?, what: String): JsonObject =
        element as? JsonObject ?: throw NodeException(0, null, "Invalid $what response.")

    private fun <T> decodeList(
        element: JsonElement,
        key: String,
        serializer: KSerializer<T>,
    ): List<T> {
        val obj = element as? JsonObject
            ?: throw NodeException(0, null, "Invalid $key response.")
        return decodeArray(obj[key], key, serializer)
    }

    private fun <T> decodeArray(
        element: JsonElement?,
        key: String,
        serializer: KSerializer<T>,
    ): List<T> {
        val array = element as? JsonArray
            ?: throw NodeException(0, null, "Response is missing '$key'.")
        return array.map { decode(serializer, it) }
    }

    private fun <T> decode(serializer: KSerializer<T>, element: JsonElement): T {
        return try {
            json.decodeFromJsonElement(serializer, element)
        } catch (_: Exception) {
            throw NodeException(0, null, "Agent Node response did not match the contract.")
        }
    }

    companion object {
        private val JSON_MEDIA = "application/json; charset=utf-8".toMediaType()

        val DefaultJson: Json = NodeJson

        fun create(): HttpNodeClient = HttpNodeClient()

        internal fun buildClient(origin: String): OkHttpClient {
            QrPayloadParser.normalizeOrigin(origin).toHttpUrl()
            return OkHttpClient.Builder()
                .connectTimeout(15, TimeUnit.SECONDS)
                .writeTimeout(30, TimeUnit.SECONDS)
                .readTimeout(30, TimeUnit.SECONDS)
                .callTimeout(60, TimeUnit.SECONDS)
                .build()
        }
    }
}
