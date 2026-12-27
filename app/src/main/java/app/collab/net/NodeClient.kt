package app.collab.net

import app.collab.model.NodeAgent
import app.collab.model.NodeAgentDetail
import app.collab.model.NodeInfo
import app.collab.model.NodeProvider
import app.collab.model.PairRequest
import app.collab.model.ProjectInfo
import app.collab.model.WorkerAbortRequest
import app.collab.model.WorkerCreateRequest
import app.collab.model.WorkerSteerRequest
import app.collab.model.WorkerSummary
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.intOrNull
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull

class QrFormatException(message: String, cause: Throwable? = null) : Exception(message, cause)

internal val NodeJson: Json = Json {
    ignoreUnknownKeys = true
    isLenient = true
    encodeDefaults = true
    explicitNulls = false
    coerceInputValues = true
}

data class QrPayload(
    val nodeId: String,
    val origin: String,
    val code: String,
    val name: String,
)

data class NodeConnection(
    val nodeId: String,
    val origin: String,
    val nodeName: String,
    val deviceId: String,
    val token: String,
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

/** Latest-only Agent Node HTTP boundary. Plaintext HTTP on the trusted LAN only. */
interface NodeGateway {
    suspend fun pair(qr: QrPayload, deviceName: String): NodeConnection

    suspend fun getNode(connection: NodeConnection): NodeInfo

    suspend fun getProjects(connection: NodeConnection): List<ProjectInfo>

    suspend fun getAgents(connection: NodeConnection): List<NodeAgent>

    suspend fun getAgent(connection: NodeConnection, id: String): NodeAgentDetail

    suspend fun getProviders(connection: NodeConnection): List<NodeProvider>

    suspend fun readProject(
        connection: NodeConnection,
        projectId: String,
        path: String,
        offset: Int,
        limit: Int,
    ): JsonObject

    suspend fun getWorkers(
        connection: NodeConnection,
        activeOnly: Boolean = false,
        after: String? = null,
        limit: Int = 100,
    ): WorkerPage

    suspend fun getWorker(connection: NodeConnection, id: String): WorkerSummary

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
}

/** Strict QR parser: exact latest-only keys `{v,nodeId,origin,code,name}` and plain HTTP origin. */
object QrPayloadParser {
    private const val MAX_QR_CHARS = 8192
    private const val MAX_NODE_ID_CHARS = 64
    private const val MAX_CODE_CHARS = 256
    private const val MAX_NAME_CHARS = 100
    private val NODE_ID = Regex("^[A-Za-z0-9][A-Za-z0-9._-]{0,63}$")
    private val EXPECTED_KEYS = setOf("v", "nodeId", "origin", "code", "name")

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
            throw QrFormatException("QR payload must contain exactly v, nodeId, origin, code and name.")
        }
        val v = (obj["v"] as? JsonPrimitive)?.takeIf { !it.isString }?.intOrNull
            ?: throw QrFormatException("QR payload is missing version.")
        if (v != 1) throw QrFormatException("Unsupported pairing QR version.")

        val nodeId = obj["nodeId"].strictString()?.trim().orEmpty()
        if (nodeId.length > MAX_NODE_ID_CHARS || !NODE_ID.matches(nodeId)) {
            throw QrFormatException("QR payload has an invalid nodeId.")
        }
        val origin = normalizeOrigin(
            obj["origin"].strictString() ?: throw QrFormatException("QR payload is missing origin."),
        )
        val code = obj["code"].strictString()?.trim().orEmpty()
        if (code.isEmpty() || code.length > MAX_CODE_CHARS ||
            code.any { it.isWhitespace() || it.isISOControl() }
        ) {
            throw QrFormatException("QR payload has an invalid pairing code.")
        }
        val rawName = obj["name"].strictString()
            ?: throw QrFormatException("QR payload is missing name.")
        val name = rawName.trim()
        if (name.isEmpty() || name.length > MAX_NAME_CHARS) {
            throw QrFormatException("QR payload has an invalid node name.")
        }
        return QrPayload(nodeId = nodeId, origin = origin, code = code, name = name)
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
