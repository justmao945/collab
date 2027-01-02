package app.collab.net

import app.collab.model.NodeAgent
import app.collab.model.NodeAgentDetail
import app.collab.model.NodeConnection
import app.collab.model.NodeEndpoint
import app.collab.model.NodeInfo
import app.collab.model.NodeProvider
import app.collab.model.PairRequest
import app.collab.model.PairResponse
import app.collab.model.ProjectGitRequest
import app.collab.model.ProjectGitResult
import app.collab.model.ProjectGlobRequest
import app.collab.model.ProjectInfo
import app.collab.model.ProjectReadRequest
import app.collab.model.ProjectSearchRequest
import app.collab.model.ProjectSearchResult
import app.collab.model.ResourceContent
import app.collab.model.ResourceListRequest
import app.collab.model.ResourcePage
import app.collab.model.WorkerAbortRequest
import app.collab.model.WorkerCreateRequest
import app.collab.model.WorkerResult
import app.collab.model.WorkerSteerRequest
import app.collab.model.WorkerSummary
import kotlin.coroutines.coroutineContext
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/**
 * Sealed-channel NodeGateway: multiplexes requests by id over one WebSocket per node+endpoint,
 * reopens sockets on failure and retries bounded idempotent transport failures.
 */
class ChannelNodeClient internal constructor(
    private val maxTransportAttempts: Int = 3,
    private val retryBaseDelayMs: Long = 300L,
    private val pingIntervalMs: Long = ChannelSocket.PING_INTERVAL_MS,
    private val connectTimeoutFor: (NodeEndpoint) -> Long = { ChannelSocket.timeoutFor(it) },
) : NodeGateway {
    private data class SocketKey(val nodeId: String, val endpoint: NodeEndpoint)

    private class LiveSocket(
        val channelKey: String,
        val socket: ChannelSocket,
    ) {
        val lock = Any()
        val pending = HashMap<String, CompletableDeferred<ChannelNodeCodec.ParsedResponse>>()
        var nextId = 1L
        var dead: Throwable? = null
    }

    private val sockets = HashMap<SocketKey, LiveSocket>()
    private val socketsLock = Any()
    private val openMutex = Mutex()
    private val json = NodeJson

    override suspend fun pair(qr: QrPayload, endpoint: NodeEndpoint, deviceName: String): NodeConnection {
        val payload = json.encodeToString(
            PairRequest.serializer(),
            PairRequest(
                nodeId = qr.nodeId,
                code = qr.code,
                deviceName = deviceName.trim().ifEmpty { "Android" },
            ),
        )
        val transport = NodeConnection(
            nodeId = qr.nodeId,
            nodeName = qr.name,
            deviceId = "",
            token = "",
            key = qr.key,
            endpoint = endpoint,
        )
        val element = executeJson(
            connection = transport,
            method = "POST",
            path = "/v1/pair",
            body = payload.toByteArray(Charsets.UTF_8),
            headers = JSON_HEADERS,
            retryTransport = false,
        )
        val obj = element as? JsonObject ?: throw NodeException(0, null, "Invalid pairing response.")
        val parsed = ChannelNodeCodec.decode(PairResponse.serializer(), obj)
        if (parsed.nodeId.isBlank() || parsed.nodeId != qr.nodeId) {
            throw NodeException(0, "node_identity_mismatch", "Pairing response nodeId does not match the QR.")
        }
        if (parsed.nodeName.isBlank() || parsed.deviceId.isBlank() || parsed.deviceToken.isBlank()) {
            throw NodeException(0, null, "Pairing response is missing required fields.")
        }
        return NodeConnection(
            nodeId = parsed.nodeId,
            nodeName = parsed.nodeName,
            deviceId = parsed.deviceId,
            token = parsed.deviceToken,
            key = qr.key,
            endpoint = endpoint,
        )
    }

    override suspend fun getNode(connection: NodeConnection): NodeInfo {
        val element = executeJson(
            connection,
            "GET",
            ChannelNodeCodec.buildPath(listOf("v1", "node")),
            headers = ChannelNodeCodec.authorizedHeaders(connection),
        )
        return ChannelNodeCodec.decode(NodeInfo.serializer(), ChannelNodeCodec.requireObject(element, "node"))
    }

    override suspend fun getProjects(connection: NodeConnection): List<ProjectInfo> {
        val element = executeJson(
            connection,
            "GET",
            ChannelNodeCodec.buildPath(listOf("v1", "projects")),
            headers = ChannelNodeCodec.authorizedHeaders(connection),
        )
        return ChannelNodeCodec.decodeList(element, "projects", ProjectInfo.serializer())
    }

    override suspend fun getAgents(connection: NodeConnection): List<NodeAgent> {
        val element = executeJson(
            connection,
            "GET",
            ChannelNodeCodec.buildPath(listOf("v1", "agents")),
            headers = ChannelNodeCodec.authorizedHeaders(connection),
        )
        return ChannelNodeCodec.decodeList(element, "agents", NodeAgent.serializer())
    }

    override suspend fun getAgent(connection: NodeConnection, id: String): NodeAgentDetail {
        val element = executeJson(
            connection,
            "GET",
            ChannelNodeCodec.buildPath(listOf("v1", "agents", id)),
            headers = ChannelNodeCodec.authorizedHeaders(connection),
        )
        val detail = ChannelNodeCodec.decode(NodeAgentDetail.serializer(), ChannelNodeCodec.requireObject(element, "agent"))
        if (detail.id != id) {
            throw NodeException(0, null, "Agent detail id did not match the requested agent.")
        }
        return detail
    }

    override suspend fun getProviders(connection: NodeConnection): List<NodeProvider> {
        val element = executeJson(
            connection,
            "GET",
            ChannelNodeCodec.buildPath(listOf("v1", "providers")),
            headers = ChannelNodeCodec.authorizedHeaders(connection),
        )
        return ChannelNodeCodec.decodeList(element, "providers", NodeProvider.serializer())
    }

    override suspend fun getWorkers(
        connection: NodeConnection,
        activeOnly: Boolean,
        after: String?,
        limit: Int,
    ): WorkerPage {
        val query = buildList {
            add("limit" to limit.coerceIn(1, 200).toString())
            if (activeOnly) add("active" to "true")
            after?.trim()?.takeIf { it.isNotEmpty() }?.let { add("after" to it) }
        }
        val element = executeJson(
            connection,
            "GET",
            ChannelNodeCodec.buildPath(listOf("v1", "workers"), query),
            headers = ChannelNodeCodec.authorizedHeaders(connection),
        )
        val obj = element as? JsonObject ?: throw NodeException(0, null, "Invalid workers response.")
        val workers = ChannelNodeCodec.decodeArray(obj["workers"], "workers", WorkerSummary.serializer())
        val next = (obj["nextCursor"] as? JsonPrimitive)
            ?.takeIf { it.isString }?.content.orEmpty()
        return WorkerPage(workers = workers, nextCursor = next)
    }

    override suspend fun getWorker(connection: NodeConnection, id: String): WorkerSummary {
        val element = executeJson(
            connection,
            "GET",
            ChannelNodeCodec.buildPath(listOf("v1", "workers", id)),
            headers = ChannelNodeCodec.authorizedHeaders(connection),
        )
        return ChannelNodeCodec.decode(WorkerSummary.serializer(), ChannelNodeCodec.requireObject(element, "worker"))
    }

    override suspend fun getWorkerResult(connection: NodeConnection, id: String): WorkerResult {
        val element = executeJson(
            connection,
            "GET",
            ChannelNodeCodec.buildPath(listOf("v1", "workers", id, "result")),
            headers = ChannelNodeCodec.authorizedHeaders(connection),
        )
        return ChannelNodeCodec.decode(WorkerResult.serializer(), ChannelNodeCodec.requireObject(element, "result"))
    }

    override suspend fun listResources(connection: NodeConnection, request: ResourceListRequest): ResourcePage =
        channelNodeResourceList(connection, request) { c, p, b ->
            executeJson(c, "POST", p, b, ChannelNodeCodec.authorizedJsonHeaders(c))
        }

    override suspend fun readResource(connection: NodeConnection, id: String, path: String?, offset: Long, length: Int): ResourceContent =
        channelNodeResourceContent(connection, id, path, offset, length) { c, p, b ->
            executeJson(c, "POST", p, b, ChannelNodeCodec.authorizedJsonHeaders(c))
        }

    override suspend fun projectList(connection: NodeConnection): List<ProjectInfo> {
        val element = executeJson(
            connection,
            "POST",
            ChannelNodeCodec.buildPath(listOf("v1", "project", "list")),
            body = "{}".toByteArray(Charsets.UTF_8),
            headers = ChannelNodeCodec.authorizedJsonHeaders(connection),
        )
        val obj = element as? JsonObject ?: throw NodeException(0, null, "Invalid project list response.")
        return ChannelNodeCodec.decodeArray(obj["projects"], "projects", ProjectInfo.serializer())
    }

    override suspend fun projectRead(
        connection: NodeConnection,
        request: ProjectReadRequest,
    ): JsonObject {
        val body = json.encodeToString(ProjectReadRequest.serializer(), request)
        val element = executeJson(
            connection,
            "POST",
            ChannelNodeCodec.buildPath(listOf("v1", "project", "read")),
            body = body.toByteArray(Charsets.UTF_8),
            headers = ChannelNodeCodec.authorizedJsonHeaders(connection),
        )
        return ChannelNodeCodec.requireObject(element, "projectRead")
    }

    override suspend fun projectSearch(
        connection: NodeConnection,
        request: ProjectSearchRequest,
    ): ProjectSearchResult = postProjectSearch(connection, "search", request, null)

    override suspend fun projectGrep(
        connection: NodeConnection,
        request: ProjectSearchRequest,
    ): ProjectSearchResult = postProjectSearch(connection, "grep", request, null)

    override suspend fun projectGlob(
        connection: NodeConnection,
        request: ProjectGlobRequest,
    ): ProjectSearchResult = postProjectSearch(
        connection,
        "glob",
        null,
        json.encodeToString(ProjectGlobRequest.serializer(), request),
    )

    private suspend fun postProjectSearch(
        connection: NodeConnection,
        route: String,
        textRequest: ProjectSearchRequest?,
        encodedBody: String?,
    ): ProjectSearchResult {
        val body = encodedBody ?: json.encodeToString(ProjectSearchRequest.serializer(), textRequest!!)
        val element = executeJson(
            connection,
            "POST",
            ChannelNodeCodec.buildPath(listOf("v1", "project", route)),
            body = body.toByteArray(Charsets.UTF_8),
            headers = ChannelNodeCodec.authorizedJsonHeaders(connection),
        )
        val obj = element as? JsonObject ?: throw NodeException(0, null, "Invalid project $route response.")
        return NodeJson.decodeFromString(ProjectSearchResult.serializer(), obj.toString())
    }

    override suspend fun projectGit(
        connection: NodeConnection,
        request: ProjectGitRequest,
    ): ProjectGitResult {
        val body = json.encodeToString(ProjectGitRequest.serializer(), request)
        val element = executeJson(
            connection,
            "POST",
            ChannelNodeCodec.buildPath(listOf("v1", "project", "git")),
            body = body.toByteArray(Charsets.UTF_8),
            headers = ChannelNodeCodec.authorizedJsonHeaders(connection),
        )
        val obj = element as? JsonObject ?: throw NodeException(0, null, "Invalid project git response.")
        return NodeJson.decodeFromString(ProjectGitResult.serializer(), obj.toString())
    }

    override suspend fun createWorker(
        connection: NodeConnection,
        request: WorkerCreateRequest,
    ): WorkerSummary {
        val body = json.encodeToString(WorkerCreateRequest.serializer(), request)
        val element = executeJson(
            connection,
            "POST",
            ChannelNodeCodec.buildPath(listOf("v1", "workers")),
            body = body.toByteArray(Charsets.UTF_8),
            headers = ChannelNodeCodec.authorizedJsonHeaders(connection),
        )
        return ChannelNodeCodec.decode(WorkerSummary.serializer(), ChannelNodeCodec.requireObject(element, "worker"))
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
        val element = executeJson(
            connection,
            "POST",
            ChannelNodeCodec.buildPath(listOf("v1", "workers", workerId, "steer")),
            body = body.toByteArray(Charsets.UTF_8),
            headers = ChannelNodeCodec.authorizedJsonHeaders(connection),
        )
        return ChannelNodeCodec.decode(WorkerSummary.serializer(), ChannelNodeCodec.requireObject(element, "worker"))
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
        val element = executeJson(
            connection,
            "POST",
            ChannelNodeCodec.buildPath(listOf("v1", "workers", workerId, "abort")),
            body = body.toByteArray(Charsets.UTF_8),
            headers = ChannelNodeCodec.authorizedJsonHeaders(connection),
        )
        return ChannelNodeCodec.decode(WorkerSummary.serializer(), ChannelNodeCodec.requireObject(element, "worker"))
    }

    override suspend fun connect(connection: NodeConnection) {
        acquireSocket(connection)
    }

    override fun closeNode(nodeId: String) {
        val removed = synchronized(socketsLock) {
            val entries = sockets.entries.filter { it.key.nodeId == nodeId }
            entries.forEach { sockets.remove(it.key) }
            entries.map { it.value }
        }
        val error = NodeTransportException("Agent Node pairing was removed.")
        for (live in removed) {
            failLive(live, error)
            live.socket.shutdown(error)
        }
    }

    private suspend fun executeJson(
        connection: NodeConnection,
        method: String,
        path: String,
        body: ByteArray? = null,
        headers: Map<String, String> = emptyMap(),
        retryTransport: Boolean = true,
    ): JsonElement {
        if (body != null && body.size > ChannelCrypto.MAX_REQUEST_BODY_BYTES) {
            throw NodeException(0, null, "Agent Node request body exceeds 1 MiB.")
        }
        var attempt = 0
        while (true) {
            attempt++
            try {
                coroutineContext.ensureActive()
                val responseText = sendRequest(connection, method, path, body, headers)
                if (responseText.isBlank()) {
                    throw NodeException(0, null, "Agent Node returned an empty response.")
                }
                return try {
                    json.parseToJsonElement(responseText)
                } catch (_: Exception) {
                    throw NodeException(0, null, "Agent Node returned invalid JSON.")
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: NodeException) {
                throw e
            } catch (e: NodeTransportException) {
                coroutineContext.ensureActive()
                if (!retryTransport || attempt >= maxTransportAttempts) throw e
                delay(retryBaseDelayMs * attempt)
            }
        }
    }

    private suspend fun sendRequest(
        connection: NodeConnection,
        method: String,
        path: String,
        body: ByteArray?,
        headers: Map<String, String>,
    ): String {
        val live = acquireSocket(connection)
        val deferred = CompletableDeferred<ChannelNodeCodec.ParsedResponse>()
        val id = synchronized(live.lock) {
            live.dead?.let { throw it }
            val generated = "r${live.nextId++}"
            live.pending[generated] = deferred
            generated
        }
        val request = ChannelRequest(
            id = id,
            method = method,
            path = path,
            headers = headers,
            body = body?.takeIf { it.isNotEmpty() }?.let { ChannelCrypto.encodeBase64(it) },
        )
        val payload = ChannelPayloadJson.encodeToString(ChannelRequest.serializer(), request)
            .toByteArray(Charsets.UTF_8)
        try {
            live.socket.sendSealed(payload)
        } catch (e: CancellationException) {
            synchronized(live.lock) { live.pending.remove(id) }
            throw e
        } catch (e: Exception) {
            synchronized(live.lock) { live.pending.remove(id) }
            val error = e as? NodeTransportException
                ?: NodeTransportException(e.message ?: "Agent Node request send failed.", e)
            failLive(live, error)
            live.socket.shutdown(error)
            throw error
        }
        val response = try {
            deferred.await()
        } catch (e: CancellationException) {
            synchronized(live.lock) { live.pending.remove(id) }
            throw e
        }
        val bodyText = response.body.toString(Charsets.UTF_8)
        if (response.status !in 200..299) {
            throw ChannelNodeCodec.parseNodeError(response.status, bodyText)
        }
        return bodyText
    }

    private suspend fun acquireSocket(connection: NodeConnection): LiveSocket {
        val socketKey = SocketKey(connection.nodeId, connection.endpoint)
        val existing = synchronized(socketsLock) { sockets[socketKey] }
        if (existing != null && isAlive(existing, connection.key)) return existing
        return openMutex.withLock {
            val current = synchronized(socketsLock) { sockets[socketKey] }
            if (current != null && isAlive(current, connection.key)) return@withLock current
            val replaced = synchronized(socketsLock) { sockets.remove(socketKey) }
            if (replaced != null) {
                val error = NodeTransportException("Agent Node channel reopened.")
                failLive(replaced, error)
                replaced.socket.shutdown(error)
            }
            val socket = try {
                ChannelSocket.connect(
                    endpoint = connection.endpoint,
                    nodeId = connection.nodeId,
                    keyBase64 = connection.key,
                    connectTimeoutMs = connectTimeoutFor(connection.endpoint),
                    pingIntervalMs = pingIntervalMs,
                )
            } catch (e: CancellationException) {
                throw e
            } catch (e: NodeException) {
                throw e
            } catch (e: Exception) {
                throw e as? NodeTransportException
                    ?: NodeTransportException("Agent Node connection failed: ${e.message}", e)
            }
            val live = LiveSocket(connection.key, socket)
            synchronized(socketsLock) { sockets[socketKey] = live }
            socket.setListener(object : ChannelSocket.Listener {
                override fun onChannelMessage(payload: ByteArray) {
                    handleMessage(live, payload)
                }

                override fun onChannelClosed(error: Throwable) {
                    handleClosed(live, error)
                }
            })
            synchronized(live.lock) { live.dead }?.let { throw it }
            live
        }
    }

    private fun isAlive(live: LiveSocket, key: String): Boolean =
        synchronized(live.lock) { live.dead == null } && live.channelKey == key && live.socket.isOpen

    private fun handleMessage(live: LiveSocket, payload: ByteArray) {
        val parsed = try {
            ChannelNodeCodec.parseResponse(payload)
        } catch (e: Exception) {
            val error = NodeTransportException("Agent Node sent an invalid response.", e)
            failLive(live, error)
            live.socket.reject(ChannelCloseCodes.BAD_FRAME, "invalid response", error)
            return
        }
        val deferred = synchronized(live.lock) { live.pending.remove(parsed.id) }
        deferred?.complete(parsed)
    }

    private fun handleClosed(live: LiveSocket, error: Throwable) {
        failLive(live, error)
    }

    private fun failLive(live: LiveSocket, error: Throwable) {
        val pending = synchronized(live.lock) {
            if (live.dead == null) live.dead = error
            val list = live.pending.values.toList()
            live.pending.clear()
            list
        }
        for (deferred in pending) deferred.completeExceptionally(error)
        synchronized(socketsLock) {
            val iterator = sockets.entries.iterator()
            while (iterator.hasNext()) {
                if (iterator.next().value === live) iterator.remove()
            }
        }
    }

    companion object {
        private const val JSON_CONTENT_TYPE = "application/json; charset=utf-8"
        private val JSON_HEADERS = mapOf("Content-Type" to JSON_CONTENT_TYPE)

        fun create(): ChannelNodeClient = ChannelNodeClient()
    }
}
