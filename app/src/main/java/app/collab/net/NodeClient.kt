package app.collab.net

import app.collab.model.NodeAgent
import app.collab.model.NodeAgentDetail
import app.collab.model.NodeConnection
import app.collab.model.NodeEndpoint
import app.collab.model.NodeInfo
import app.collab.model.NodeProvider
import app.collab.model.ProjectGitRequest
import app.collab.model.ProjectGitResult
import app.collab.model.ProjectGlobRequest
import app.collab.model.ProjectInfo
import app.collab.model.ProjectReadRequest
import app.collab.model.ProjectSearchRequest
import app.collab.model.ProjectSearchResult
import app.collab.model.RESOURCE_CONTENT_CHUNK_BYTES
import app.collab.model.ResourceContent
import app.collab.model.ResourceListRequest
import app.collab.model.ResourcePage
import app.collab.model.WorkerCreateRequest
import app.collab.model.WorkerResult
import app.collab.model.WorkerSummary
import java.net.URI
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.intOrNull

class QrFormatException(message: String, cause: Throwable? = null) : Exception(message, cause)

internal val NodeJson: Json = Json {
    ignoreUnknownKeys = true
    isLenient = true
    encodeDefaults = true
    explicitNulls = false
    coerceInputValues = true
}

/** Latest-only pairing QR v2: exact keys `{v,nodeId,name,key,endpoints,code}`. */
data class QrPayload(
    val nodeId: String,
    val name: String,
    val key: String,
    val endpoints: List<NodeEndpoint>,
    val code: String,
)

data class WorkerPage(
    val workers: List<WorkerSummary>,
    val nextCursor: String,
)

class NodeException(
    val status: Int,
    val code: String?,
    override val message: String,
) : Exception(message)

class NodeTransportException(message: String, cause: Throwable? = null) : Exception(message, cause)

/** Latest-only Agent Node boundary over the sealed WebSocket channel. */
interface NodeGateway {
    suspend fun pair(qr: QrPayload, endpoint: NodeEndpoint, deviceName: String): NodeConnection

    suspend fun getNode(connection: NodeConnection): NodeInfo

    suspend fun getProjects(connection: NodeConnection): List<ProjectInfo>

    suspend fun getAgents(connection: NodeConnection): List<NodeAgent>

    suspend fun getAgent(connection: NodeConnection, id: String): NodeAgentDetail

    suspend fun getProviders(connection: NodeConnection): List<NodeProvider>

    suspend fun getWorkers(
        connection: NodeConnection,
        activeOnly: Boolean = false,
        after: String? = null,
        limit: Int = 100,
    ): WorkerPage

    suspend fun getWorker(connection: NodeConnection, id: String): WorkerSummary

    /** Terminal result digest from `GET /v1/workers/{id}/result` (404 on older Nodes). */
    suspend fun getWorkerResult(connection: NodeConnection, id: String): WorkerResult

    /** Metadata-only resource list from `POST /v1/resources/list`. */
    suspend fun listResources(
        connection: NodeConnection,
        request: ResourceListRequest = ResourceListRequest(),
    ): ResourcePage = throw NodeException(0, "not_supported", "resource list is unavailable")

    /** Bounded chunk of an indexed resource or HTML subresource from `POST /v1/resources/content`. */
    suspend fun readResource(
        connection: NodeConnection,
        id: String,
        path: String? = null,
        offset: Long = 0,
        length: Int = RESOURCE_CONTENT_CHUNK_BYTES,
    ): ResourceContent = throw NodeException(0, "not_supported", "resource content is unavailable")

    /** Read-only project list from `POST /v1/project/list`. */
    suspend fun projectList(connection: NodeConnection): List<ProjectInfo> =
        throw NodeException(0, "not_supported", "project list is unavailable")

    /** Bounded project file/directory read from `POST /v1/project/read`. */
    suspend fun projectRead(connection: NodeConnection, request: ProjectReadRequest): JsonObject =
        throw NodeException(0, "not_supported", "project read is unavailable")

    /** Literal-substring project text search from `POST /v1/project/search`. */
    suspend fun projectSearch(
        connection: NodeConnection,
        request: ProjectSearchRequest,
    ): ProjectSearchResult = throw NodeException(0, "not_supported", "project search is unavailable")

    /** Regexp project text search from `POST /v1/project/grep`. */
    suspend fun projectGrep(
        connection: NodeConnection,
        request: ProjectSearchRequest,
    ): ProjectSearchResult = throw NodeException(0, "not_supported", "project grep is unavailable")

    /** Project path glob from `POST /v1/project/glob`. */
    suspend fun projectGlob(
        connection: NodeConnection,
        request: ProjectGlobRequest,
    ): ProjectSearchResult = throw NodeException(0, "not_supported", "project glob is unavailable")

    /** Bounded read-only project git status/diff/log from `POST /v1/project/git`. */
    suspend fun projectGit(
        connection: NodeConnection,
        request: ProjectGitRequest,
    ): ProjectGitResult = throw NodeException(0, "not_supported", "project git is unavailable")

    suspend fun createWorker(
        connection: NodeConnection,
        request: WorkerCreateRequest,
    ): WorkerSummary

    suspend fun steerWorker(
        connection: NodeConnection,
        workerId: String,
        requestId: String,
        message: String,
    ): WorkerSummary

    suspend fun abortWorker(
        connection: NodeConnection,
        workerId: String,
        requestId: String,
    ): WorkerSummary

    /** Opens/ensures the channel for [connection]'s endpoint before a routed request. */
    suspend fun connect(connection: NodeConnection) {}

    /** Drops cached channel sockets for a locally unpaired node. */
    fun closeNode(nodeId: String) {}
}

/** Strict QR parser: v2 only, exact latest-only keys, ws:// endpoints without paths. */
object QrPayloadParser {
    private const val MAX_QR_CHARS = 8192
    private const val MAX_NODE_ID_CHARS = 64
    private const val MAX_CODE_CHARS = 256
    private const val MAX_NAME_CHARS = 100
    private const val QR_VERSION = 2
    private val NODE_ID = Regex("^[A-Za-z0-9][A-Za-z0-9._-]{0,63}$")
    private val EXPECTED_KEYS = setOf("v", "nodeId", "name", "key", "endpoints", "code")
    private val ENDPOINT_KEYS = setOf("type", "url")

    fun parse(raw: String): QrPayload {
        if (raw.length > MAX_QR_CHARS) throw QrFormatException("QR payload is too large.")
        val element = try {
            NodeJson.parseToJsonElement(raw.trim())
        } catch (e: Exception) {
            throw QrFormatException("QR payload is not JSON.", e)
        }
        val obj = element as? JsonObject
            ?: throw QrFormatException("QR payload must be a JSON object.")
        if (obj.keys != EXPECTED_KEYS) {
            throw QrFormatException("QR payload must contain exactly v, nodeId, name, key, endpoints and code.")
        }
        val v = (obj["v"] as? JsonPrimitive)?.takeIf { !it.isString }?.intOrNull
            ?: throw QrFormatException("QR payload is missing version.")
        if (v != QR_VERSION) throw QrFormatException("Unsupported pairing QR version.")

        val nodeId = obj["nodeId"].strictString()?.trim().orEmpty()
        if (nodeId.length > MAX_NODE_ID_CHARS || !NODE_ID.matches(nodeId)) {
            throw QrFormatException("QR payload has an invalid nodeId.")
        }
        val rawName = obj["name"].strictString()
            ?: throw QrFormatException("QR payload is missing name.")
        val name = rawName.trim()
        if (name.isEmpty() || name.length > MAX_NAME_CHARS) {
            throw QrFormatException("QR payload has an invalid node name.")
        }
        val key = obj["key"].strictString()
            ?: throw QrFormatException("QR payload is missing key.")
        try {
            val keyBytes = ChannelCrypto.decodeBase64Strict(key)
            if (keyBytes.size != ChannelCrypto.KEY_BYTES) {
                throw QrFormatException("QR payload key must be 32 bytes.")
            }
        } catch (e: QrFormatException) {
            throw e
        } catch (e: Exception) {
            throw QrFormatException("QR payload has an invalid key.", e)
        }
        val endpointsElement = obj["endpoints"] as? JsonArray
            ?: throw QrFormatException("QR payload is missing endpoints.")
        if (endpointsElement.isEmpty()) {
            throw QrFormatException("QR payload must contain at least one endpoint.")
        }
        val endpoints = endpointsElement.map { endpointElement ->
            val endpointObj = endpointElement as? JsonObject
                ?: throw QrFormatException("QR endpoint must be a JSON object.")
            if (endpointObj.keys != ENDPOINT_KEYS) {
                throw QrFormatException("QR endpoint must contain exactly type and url.")
            }
            val type = endpointObj["type"].strictString()
                ?: throw QrFormatException("QR endpoint is missing type.")
            if (type != NodeEndpoint.TYPE_LAN && type != NodeEndpoint.TYPE_RELAY) {
                throw QrFormatException("QR endpoint type must be lan or relay.")
            }
            val rawUrl = endpointObj["url"].strictString()
                ?: throw QrFormatException("QR endpoint is missing url.")
            NodeEndpoint(type = type, url = normalizeEndpointUrl(rawUrl))
        }
        val code = obj["code"].strictString()?.trim().orEmpty()
        if (code.isEmpty() || code.length > MAX_CODE_CHARS ||
            code.any { it.isWhitespace() || it.isISOControl() }
        ) {
            throw QrFormatException("QR payload has an invalid pairing code.")
        }
        return QrPayload(
            nodeId = nodeId,
            name = name,
            key = key,
            endpoints = endpoints,
            code = code,
        )
    }

    /** Validates `ws://HOST:PORT` with no path, query, fragment or credentials. */
    fun normalizeEndpointUrl(raw: String): String {
        val text = raw.trim()
        if (text.isEmpty() || text.any { it.isWhitespace() || it.isISOControl() }) {
            throw QrFormatException("Agent Node endpoint is not a valid URL.")
        }
        val uri = try {
            URI(text)
        } catch (e: Exception) {
            throw QrFormatException("Agent Node endpoint is not a valid URL.", e)
        }
        if (uri.scheme == null || !uri.scheme.equals("ws", ignoreCase = true)) {
            throw QrFormatException("Agent Node endpoint must use ws://.")
        }
        if (uri.rawUserInfo != null) {
            throw QrFormatException("Agent Node endpoint must not contain credentials.")
        }
        if (!uri.rawPath.isNullOrEmpty()) {
            throw QrFormatException("Agent Node endpoint must not contain a path.")
        }
        if (uri.rawQuery != null || uri.rawFragment != null) {
            throw QrFormatException("Agent Node endpoint must not contain a query or fragment.")
        }
        if (uri.port !in 1..65535) {
            throw QrFormatException("Agent Node endpoint must include a port.")
        }
        val rawHost = uri.host?.takeIf { it.isNotBlank() }
            ?: throw QrFormatException("Agent Node endpoint is missing a host.")
        val host = rawHost.lowercase()
        val bracketedHost = when {
            host.startsWith("[") -> host
            host.contains(':') -> "[$host]"
            else -> host
        }
        return "ws://$bracketedHost:${uri.port}"
    }

    private fun JsonElement?.strictString(): String? {
        val primitive = this as? JsonPrimitive ?: return null
        if (primitive is JsonNull || !primitive.isString) return null
        return primitive.content
    }
}
