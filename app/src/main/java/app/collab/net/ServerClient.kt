package app.collab.net

import app.collab.model.ChildProfile
import app.collab.model.ModelInfo
import app.collab.model.PairRequest
import app.collab.model.PairResponse
import app.collab.model.ProfileWriteRequest
import app.collab.model.ProjectInfo
import app.collab.model.WorkerAbortRequest
import app.collab.model.WorkerCreateRequest
import app.collab.model.WorkerSnapshot
import app.collab.model.WorkerSteerRequest
import java.io.IOException
import java.security.MessageDigest
import java.security.SecureRandom
import java.security.cert.CertificateException
import java.security.cert.X509Certificate
import java.util.Base64
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import javax.net.ssl.SSLContext
import javax.net.ssl.TrustManager
import javax.net.ssl.X509TrustManager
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

internal val ServerJson: Json = Json {
    ignoreUnknownKeys = true
    isLenient = true
    encodeDefaults = true
    explicitNulls = false
    coerceInputValues = true
}

data class QrPayload(
    val origin: String,
    val code: String,
    val spki: String,
    val name: String?,
)

data class ServerConnection(
    val origin: String,
    val spki: String,
    val serverName: String,
    val deviceId: String,
    val token: String,
)

class ServerException(
    val status: Int,
    val code: String?,
    override val message: String,
) : Exception(message)

class ServerTransportException(message: String, cause: Throwable? = null) : Exception(message, cause)

interface EventSocketHandle {
    fun close()
}

interface EventSocketListener {
    fun onOpen() {}
    fun onMessage(text: String)
    fun onFailure(error: Throwable)
    fun onClosed() {}
}

/** Shared server contract client boundary. All production calls use HTTPS with an exact SPKI pin. */
interface ServerGateway {
    suspend fun pair(qr: QrPayload, deviceName: String): ServerConnection

    suspend fun getProjects(connection: ServerConnection): List<ProjectInfo>

    suspend fun readProject(
        connection: ServerConnection,
        projectId: String,
        path: String,
        offset: Int,
        limit: Int,
    ): JsonObject

    suspend fun getCatalog(connection: ServerConnection): List<ModelInfo>

    suspend fun getProfiles(connection: ServerConnection): List<ChildProfile>

    suspend fun createProfile(
        connection: ServerConnection,
        draft: ProfileWriteRequest,
    ): ChildProfile

    suspend fun updateProfile(
        connection: ServerConnection,
        id: String,
        draft: ProfileWriteRequest,
    ): ChildProfile

    suspend fun archiveProfile(
        connection: ServerConnection,
        id: String,
        revision: Int,
    ): ChildProfile

    suspend fun getWorkers(connection: ServerConnection): List<WorkerSnapshot>

    suspend fun getWorker(connection: ServerConnection, id: String): WorkerSnapshot

    suspend fun createWorker(
        connection: ServerConnection,
        request: WorkerCreateRequest,
    ): WorkerSnapshot

    suspend fun steerWorker(
        connection: ServerConnection,
        workerId: String,
        requestId: String,
        message: String,
    ): WorkerSnapshot

    suspend fun abortWorker(
        connection: ServerConnection,
        workerId: String,
        requestId: String,
    ): WorkerSnapshot

    suspend fun getEvents(
        connection: ServerConnection,
        afterSeq: Long,
        epoch: String?,
        limit: Int = 200,
    ): JsonObject

    fun openEventsSocket(
        connection: ServerConnection,
        afterSeq: Long,
        epoch: String?,
        listener: EventSocketListener,
    ): EventSocketHandle
}

object QrPayloadParser {
    private const val MAX_QR_CHARS = 8192
    private const val MAX_CODE_CHARS = 2048
    private const val MAX_NAME_CHARS = 200
    private const val SPKI_BYTES = 32

    fun parse(raw: String): QrPayload {
        if (raw.length > MAX_QR_CHARS) throw QrFormatException("QR payload is too large.")
        val trimmed = raw.trim()
        val element = try {
            ServerJson.parseToJsonElement(trimmed)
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
        if (code.isEmpty() || code.length > MAX_CODE_CHARS) {
            throw QrFormatException("QR payload has an invalid pairing code.")
        }

        val spkiRaw = obj["spki"].strictString()
            ?: throw QrFormatException("QR payload is missing SPKI pin.")
        val spki = canonicalSpki(spkiRaw)

        val name = obj["name"].strictString()
            ?.trim()
            ?.takeIf { it.isNotEmpty() }
            ?.take(MAX_NAME_CHARS)

        return QrPayload(origin = origin, code = code, spki = spki, name = name)
    }

    fun normalizeOrigin(raw: String): String {
        val url = raw.trim().toHttpUrlOrNull()
            ?: throw QrFormatException("QR origin is not a valid URL.")
        if (!url.scheme.equals("https", ignoreCase = true)) {
            throw QrFormatException("Pairing requires HTTPS.")
        }
        if (url.username.isNotEmpty() || url.password.isNotEmpty()) {
            throw QrFormatException("QR origin must not contain credentials.")
        }
        if (url.query != null || url.fragment != null || url.encodedPath != "/") {
            throw QrFormatException("QR origin must not contain a path, query or fragment.")
        }
        return url.newBuilder().encodedPath("/").build().toString().trimEnd('/')
    }

    fun decodeSpki(base64: String): ByteArray {
        val cleaned = base64.trim()
        if (cleaned.isEmpty() || cleaned.length > 256) {
            throw QrFormatException("Invalid SPKI pin.")
        }
        if (cleaned.any { it.isWhitespace() }) throw QrFormatException("Invalid SPKI pin.")
        val padded = cleaned + "=".repeat((4 - cleaned.length % 4) % 4)
        val bytes = try {
            Base64.getDecoder().decode(padded)
        } catch (e: IllegalArgumentException) {
            throw QrFormatException("Invalid SPKI base64.", e)
        }
        if (bytes.size != SPKI_BYTES) throw QrFormatException("SPKI pin must be 32 bytes.")
        return bytes
    }

    fun canonicalSpki(base64: String): String =
        Base64.getEncoder().encodeToString(decodeSpki(base64))

    private fun JsonElement?.strictString(): String? {
        val primitive = this as? JsonPrimitive ?: return null
        if (primitive is JsonNull || !primitive.isString) return null
        return primitive.content
    }
}

/**
 * Trusts the TLS peer only when its leaf certificate's SHA-256 SubjectPublicKeyInfo equals the
 * pairing pin exactly, and the leaf certificate is currently valid. This supports the server's
 * self-signed default certificate as well as CA-issued certificates (the exact leaf SPKI pin is
 * the trust anchor). Normal hostname/SAN validation remains active through OkHttp's default
 * hostname verifier; we never install a permissive hostname verifier.
 */
class SpkiPinningTrustManager(spkiBase64: String) : X509TrustManager {
    private val expected: ByteArray = QrPayloadParser.decodeSpki(spkiBase64)

    override fun checkServerTrusted(chain: Array<X509Certificate>, authType: String) {
        val leaf = chain.firstOrNull() ?: throw CertificateException("Server sent no certificate.")
        try {
            leaf.checkValidity()
        } catch (e: CertificateException) {
            throw CertificateException("Server leaf certificate is expired or not yet valid.", e)
        }
        val actual = MessageDigest.getInstance("SHA-256").digest(leaf.publicKey.encoded)
        if (!MessageDigest.isEqual(actual, expected)) {
            throw CertificateException("Server leaf SPKI does not match the pairing pin.")
        }
    }

    override fun checkClientTrusted(chain: Array<X509Certificate>, authType: String) {
        throw CertificateException("Client certificate authentication is not supported.")
    }

    override fun getAcceptedIssuers(): Array<X509Certificate> = emptyArray()
}

class HttpServerClient internal constructor(
    private val clientProvider: (origin: String, spki: String, webSocket: Boolean) -> OkHttpClient =
        { origin, spki, webSocket -> buildPinnedClient(origin, spki, webSocket) },
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
    private val json: Json = ServerJson,
    private val maxTransportAttempts: Int = 3,
    private val retryBaseDelayMs: Long = 300L,
) : ServerGateway {
    private val clientCache = ConcurrentHashMap<String, OkHttpClient>()

    override suspend fun pair(qr: QrPayload, deviceName: String): ServerConnection {
        // Re-validate the QR payload at the network boundary; never allow HTTP or unpinned pairing.
        val origin = QrPayloadParser.normalizeOrigin(qr.origin)
        val spki = QrPayloadParser.canonicalSpki(qr.spki)
        val client = clientFor(origin, spki)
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
        val obj = response as? JsonObject ?: throw ServerException(0, null, "Invalid pairing response.")
        val parsed = decode(PairResponse.serializer(), obj)
        if (parsed.deviceId.isBlank() || parsed.deviceToken.isBlank()) {
            throw ServerException(0, null, "Pairing response did not include a device token.")
        }
        return ServerConnection(
            origin = origin,
            spki = spki,
            serverName = parsed.serverName.ifBlank { qr.name ?: origin.toHttpUrl().host },
            deviceId = parsed.deviceId,
            token = parsed.deviceToken,
        )
    }

    override suspend fun getProjects(connection: ServerConnection): List<ProjectInfo> {
        val request = authorized(connection, url(connection, "v1", "projects"))
            .get()
            .build()
        val element = executeJson(clientFor(connection), request, retryTransport = true)
        return decodeList(element, "projects", ProjectInfo.serializer())
    }

    override suspend fun readProject(
        connection: ServerConnection,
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
            ?: throw ServerException(0, null, "Invalid project read response.")
    }

    override suspend fun getCatalog(connection: ServerConnection): List<ModelInfo> {
        val request = authorized(connection, url(connection, "v1", "catalog")).get().build()
        val element = executeJson(clientFor(connection), request, retryTransport = true)
        return decodeList(element, "models", ModelInfo.serializer())
    }

    override suspend fun getProfiles(connection: ServerConnection): List<ChildProfile> {
        val request = authorized(connection, url(connection, "v1", "profiles")).get().build()
        val element = executeJson(clientFor(connection), request, retryTransport = true)
        return decodeList(element, "profiles", ChildProfile.serializer())
    }

    override suspend fun createProfile(
        connection: ServerConnection,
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
        connection: ServerConnection,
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
        connection: ServerConnection,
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

    override suspend fun getWorkers(connection: ServerConnection): List<WorkerSnapshot> {
        val request = authorized(connection, url(connection, "v1", "workers")).get().build()
        val element = executeJson(clientFor(connection), request, retryTransport = true)
        return decodeList(element, "workers", WorkerSnapshot.serializer())
    }

    override suspend fun getWorker(connection: ServerConnection, id: String): WorkerSnapshot {
        val request = authorized(connection, url(connection, "v1", "workers", id)).get().build()
        val element = executeJson(clientFor(connection), request, retryTransport = true)
        return decodeWorker(element)
    }

    override suspend fun createWorker(
        connection: ServerConnection,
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
        connection: ServerConnection,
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
        connection: ServerConnection,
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
        connection: ServerConnection,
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
            else -> throw ServerException(0, null, "Invalid events response.")
        }
    }

    override fun openEventsSocket(
        connection: ServerConnection,
        afterSeq: Long,
        epoch: String?,
        listener: EventSocketListener,
    ): EventSocketHandle {
        val originUrl = connection.origin.toHttpUrl()
        val wsUrl = originUrl.newBuilder()
            .scheme("wss")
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

    private fun clientFor(connection: ServerConnection, webSocket: Boolean = false): OkHttpClient =
        clientFor(connection.origin, connection.spki, webSocket)

    private fun clientFor(origin: String, spki: String, webSocket: Boolean = false): OkHttpClient {
        val key = "$origin|$spki|ws=$webSocket"
        return clientCache.getOrPut(key) { clientProvider(origin, spki, webSocket) }
    }

    private fun url(connection: ServerConnection, vararg segments: String): HttpUrl {
        val builder = connection.origin.toHttpUrl().newBuilder()
        for (segment in segments) builder.addPathSegment(segment)
        return builder.build()
    }

    private fun authorized(connection: ServerConnection, url: HttpUrl): Request.Builder =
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
                                throw parseServerError(response.code, bodyText)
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
                    throw ServerException(0, null, "Server returned an empty response.")
                }
                return try {
                    json.parseToJsonElement(text)
                } catch (e: Exception) {
                    throw ServerException(0, null, "Server returned invalid JSON.",)
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: ServerException) {
                throw e
            } catch (e: IOException) {
                coroutineContext.ensureActive()
                if (!retryTransport || attempt >= maxTransportAttempts) {
                    throw ServerTransportException(
                        "Server connection failed: ${e.message ?: e.javaClass.simpleName}",
                        e,
                    )
                }
                delay(retryBaseDelayMs * attempt)
            }
        }
    }

    private fun parseServerError(status: Int, body: String): ServerException {
        val parsed = runCatching { json.parseToJsonElement(body) as? JsonObject }.getOrNull()
        val error = parsed?.get("error") as? JsonObject
        val code = (error?.get("code") as? JsonPrimitive)?.takeIf { it.isString }?.content
        val message = (error?.get("message") as? JsonPrimitive)?.takeIf { it.isString }?.content
            ?: body.trim().take(300).ifBlank { "HTTP $status" }
        return ServerException(status, code, message)
    }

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
        put("toolPolicy", draft.toolPolicy)
        put("defaultProjectId", draft.defaultProjectId.orEmpty())
        if (revision != null) put("revision", revision)
    }

    private fun decodeProfile(element: JsonElement?): ChildProfile {
        val obj = element as? JsonObject
            ?: throw ServerException(0, null, "Invalid profile response.")
        val payload = (obj["profile"] as? JsonObject) ?: obj
        return decode(ChildProfile.serializer(), payload)
    }

    private fun decodeWorker(element: JsonElement?): WorkerSnapshot {
        val obj = element as? JsonObject
            ?: throw ServerException(0, null, "Invalid worker response.")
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
                ?: throw ServerException(0, null, "Response is missing '$key'.")
            else -> throw ServerException(0, null, "Invalid list response.")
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
            throw ServerException(0, null, "Server response did not match the contract.")
        }
    }

    companion object {
        private val JSON_MEDIA = "application/json; charset=utf-8".toMediaType()

        val DefaultJson: Json = ServerJson

        fun create(): HttpServerClient = HttpServerClient()

        internal fun buildPinnedClient(
            origin: String,
            spki: String,
            webSocket: Boolean = false,
        ): OkHttpClient {
            val url = origin.toHttpUrlOrNull()
                ?: throw QrFormatException("Invalid server origin.")
            if (!url.scheme.equals("https", ignoreCase = true)) {
                throw QrFormatException("Server origin must be HTTPS.")
            }
            val trustManager = SpkiPinningTrustManager(spki)
            val sslContext = SSLContext.getInstance("TLS").apply {
                init(null, arrayOf<TrustManager>(trustManager), SecureRandom())
            }
            val builder = OkHttpClient.Builder()
                .sslSocketFactory(sslContext.socketFactory, trustManager)
                // Default OkHttp hostname verification remains active; no custom bypass verifier.
                .connectTimeout(15, TimeUnit.SECONDS)
                .writeTimeout(30, TimeUnit.SECONDS)
            if (webSocket) {
                // The server pings every 30s; never apply a 30s read timeout to an idle socket.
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
