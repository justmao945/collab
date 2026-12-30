package app.collab.net

import app.collab.model.NodeConnection
import kotlinx.serialization.KSerializer
import kotlinx.serialization.decodeFromString
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.decodeFromJsonElement
import okhttp3.HttpUrl.Companion.toHttpUrl

/** Wire helpers for ChannelNodeClient: paths, headers, response bodies and Node JSON decoding. */
internal object ChannelNodeCodec {
    private const val MAX_RESPONSE_BODY_BYTES = 8 * 1024 * 1024
    private const val JSON_CONTENT_TYPE = "application/json; charset=utf-8"
    private val json = NodeJson

    data class ParsedResponse(
        val id: String,
        val status: Int,
        val body: ByteArray,
    )

    fun buildPath(segments: List<String>, query: List<Pair<String, String>> = emptyList()): String {
        val builder = "http://node.local/".toHttpUrl().newBuilder()
        for (segment in segments) builder.addPathSegment(segment)
        for ((name, value) in query) builder.addQueryParameter(name, value)
        val url = builder.build()
        val queryPart = url.encodedQuery?.let { "?$it" }.orEmpty()
        return url.encodedPath + queryPart
    }

    fun authorizedHeaders(connection: NodeConnection): Map<String, String> =
        mapOf("Authorization" to "Bearer ${connection.token}")

    fun authorizedJsonHeaders(connection: NodeConnection): Map<String, String> =
        mapOf(
            "Authorization" to "Bearer ${connection.token}",
            "Content-Type" to JSON_CONTENT_TYPE,
        )

    fun parseResponse(payload: ByteArray): ParsedResponse {
        val text = String(payload, Charsets.UTF_8)
        val response = ChannelPayloadJson.decodeFromString(ChannelResponse.serializer(), text)
        if (response.id.isEmpty() || response.id.length > 64) {
            throw IllegalArgumentException("Invalid response id.")
        }
        val body = response.body?.takeIf { it.isNotEmpty() }?.let { raw ->
            ChannelCrypto.decodeBase64Strict(raw)
        } ?: ByteArray(0)
        if (body.size > MAX_RESPONSE_BODY_BYTES) {
            throw IllegalArgumentException("Response body exceeds 8 MiB.")
        }
        return ParsedResponse(response.id, response.status, body)
    }

    fun parseNodeError(status: Int, body: String): NodeException {
        val parsed = runCatching { json.parseToJsonElement(body) as? JsonObject }.getOrNull()
        val error = parsed?.get("error") as? JsonObject
        val code = (error?.get("code") as? JsonPrimitive)?.takeIf { it.isString }?.content
        val message = (error?.get("message") as? JsonPrimitive)?.takeIf { it.isString }?.content
            ?: body.trim().take(300).ifBlank { "HTTP $status" }
        return NodeException(status, code, message)
    }

    fun requireObject(element: JsonElement?, what: String): JsonObject =
        element as? JsonObject ?: throw NodeException(0, null, "Invalid $what response.")

    fun <T> decodeList(
        element: JsonElement,
        key: String,
        serializer: KSerializer<T>,
    ): List<T> {
        val obj = element as? JsonObject
            ?: throw NodeException(0, null, "Invalid $key response.")
        return decodeArray(obj[key], key, serializer)
    }

    fun <T> decodeArray(
        element: JsonElement?,
        key: String,
        serializer: KSerializer<T>,
    ): List<T> {
        val array = element as? JsonArray
            ?: throw NodeException(0, null, "Response is missing '$key'.")
        return array.map { decode(serializer, it) }
    }

    fun <T> decode(serializer: KSerializer<T>, element: JsonElement): T {
        return try {
            json.decodeFromJsonElement(serializer, element)
        } catch (_: Exception) {
            throw NodeException(0, null, "Agent Node response did not match the contract.")
        }
    }
}
