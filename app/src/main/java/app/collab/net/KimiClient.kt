package app.collab.net

import app.collab.model.KIMI_CHAT_ENDPOINT
import app.collab.model.KIMI_FETCH_ENDPOINT
import app.collab.model.KIMI_MODEL
import app.collab.model.KIMI_SEARCH_ENDPOINT
import app.collab.model.KimiApiException
import app.collab.model.KimiCompletion
import app.collab.model.KimiDelta
import app.collab.model.KimiHttpException
import app.collab.model.KimiSchemaException
import app.collab.model.KimiTransportException
import app.collab.model.ToolSpec
import java.io.IOException
import java.util.concurrent.TimeUnit
import kotlin.coroutines.coroutineContext
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody

interface KimiGateway {
    /**
     * Streams visible answer deltas. Reasoning and tool fragments remain attempt-local and are
     * returned only in the completed result, so a discarded retry attempt cannot leak them into
     * Director context or trigger tool execution.
     */
    suspend fun streamChat(
        apiKey: String,
        messages: JsonArray,
        tools: List<ToolSpec>,
        reasoningEffort: String,
        onDelta: (KimiDelta) -> Unit,
    ): KimiCompletion

    /**
     * Searches through the fixed Kimi Code search endpoint. Maps to
     * `{text_query, search_mode: "links"|"context", links_num: 1..6}` and validates the
     * `search_results` envelope. Returns a bounded JSON object string.
     */
    suspend fun webSearch(
        apiKey: String,
        query: String,
        count: Int,
        needContent: Boolean = false,
    ): String

    /** Fetches through the fixed Kimi Code fetch endpoint with `Accept: text/markdown`. */
    suspend fun fetch(apiKey: String, url: String): String

    /** Minimal real request used by Settings > Large models > Test. Throws on failure. */
    suspend fun testApiKey(apiKey: String)
}

/**
 * Direct HTTPS Kimi Code client. The production endpoints are fixed constants; no provider URL is
 * user configurable. Transport failures are retried with bounded backoff only before any visible
 * answer content arrives. Reasoning/tool fragments alone are safe to discard because they are not
 * persisted and tools never execute until a complete round returns. Once content is visible, a
 * retry could duplicate the answer, so the original transport error is surfaced instead.
 */
class KimiClient internal constructor(
    baseClient: OkHttpClient,
    private val chatUrl: HttpUrl,
    private val searchUrl: HttpUrl,
    private val fetchUrl: HttpUrl,
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
    private val retryBaseDelayMs: Long = 500L,
    private val maxTransportAttempts: Int = 3,
    private val json: Json = DefaultJson,
) : KimiGateway {
    private val chatClient: OkHttpClient = baseClient.newBuilder()
        .connectTimeout(15, TimeUnit.SECONDS)
        .writeTimeout(30, TimeUnit.SECONDS)
        .readTimeout(90, TimeUnit.SECONDS)
        .callTimeout(300, TimeUnit.SECONDS)
        .build()

    private val toolClient: OkHttpClient = baseClient.newBuilder()
        .connectTimeout(15, TimeUnit.SECONDS)
        .writeTimeout(15, TimeUnit.SECONDS)
        .readTimeout(30, TimeUnit.SECONDS)
        .callTimeout(45, TimeUnit.SECONDS)
        .build()

    override suspend fun streamChat(
        apiKey: String,
        messages: JsonArray,
        tools: List<ToolSpec>,
        reasoningEffort: String,
        onDelta: (KimiDelta) -> Unit,
    ): KimiCompletion {
        val payload = buildChatPayload(messages, tools, reasoningEffort)
        val request = Request.Builder()
            .url(chatUrl)
            .header("Authorization", "Bearer $apiKey")
            .header("Accept", "text/event-stream")
            .header("Content-Type", "application/json")
            .post(payload.toString().toRequestBody(JSON_MEDIA))
            .build()
        var receivedContent = false
        var attempt = 0
        while (true) {
            attempt++
            try {
                return executeStreamOnce(request) { delta ->
                    if (delta.content.isNotEmpty()) {
                        receivedContent = true
                        // Production consumers receive visible content only. Reasoning/tool deltas
                        // stay inside this attempt's KimiSseAccumulator and are discarded on retry.
                        onDelta(KimiDelta(content = delta.content))
                    }
                }
            } catch (e: CancellationException) {
                // New prompts intentionally cancel the in-flight call. OkHttp may report that as
                // an IOException, but it must never become a retry or a visible network failure.
                throw e
            } catch (e: IOException) {
                coroutineContext.ensureActive()
                if (receivedContent || attempt >= maxTransportAttempts) {
                    throw KimiTransportException("Kimi connection failed: ${e.message ?: e.javaClass.simpleName}", e)
                }
                delay(boundedBackoffMs(attempt))
            }
        }
    }

    override suspend fun webSearch(
        apiKey: String,
        query: String,
        count: Int,
        needContent: Boolean,
    ): String {
        val cleaned = query.trim()
        require(cleaned.isNotEmpty() && cleaned.length <= MAX_SEARCH_QUERY_CHARS) { "Invalid search query" }
        require(count in 1..MAX_SEARCH_COUNT) { "Search count must be 1..6" }
        val body = buildJsonObject {
            put("text_query", cleaned)
            put("search_mode", if (needContent) "context" else "links")
            put("links_num", count)
        }
        val raw = executeToolRequest(apiKey, searchUrl, body, accept = "application/json")
        return capJsonResult(validateSearchResponse(raw, count))
    }

    override suspend fun fetch(apiKey: String, url: String): String {
        val parsed = url.toHttpUrlOrNull()
            ?: throw IllegalArgumentException("Invalid fetch URL")
        require(parsed.scheme == "http" || parsed.scheme == "https") { "Only http(s) URLs can be fetched" }
        require(url.length <= MAX_FETCH_URL_CHARS) { "Fetch URL is too long" }
        val body = buildJsonObject { put("url", url) }
        return capJsonResult(executeToolRequest(apiKey, fetchUrl, body, accept = "text/markdown"))
    }

    override suspend fun testApiKey(apiKey: String) {
        val messages = buildJsonArray {
            add(
                buildJsonObject {
                    put("role", "user")
                    put("content", "Reply with OK.")
                },
            )
        }
        streamChat(
            apiKey = apiKey,
            messages = messages,
            tools = emptyList(),
            reasoningEffort = "low",
            onDelta = {},
        )
    }

    private fun buildChatPayload(
        messages: JsonArray,
        tools: List<ToolSpec>,
        reasoningEffort: String,
    ): JsonObject = buildJsonObject {
        put("model", KIMI_MODEL)
        put("messages", messages)
        put("stream", true)
        put(
            "stream_options",
            buildJsonObject { put("include_usage", true) },
        )
        put("reasoning_effort", reasoningEffort)
        if (tools.isNotEmpty()) {
            put("tool_choice", "auto")
            put(
                "tools",
                buildJsonArray {
                    for (tool in tools) {
                        add(
                            buildJsonObject {
                                put("type", "function")
                                put(
                                    "function",
                                    buildJsonObject {
                                        put("name", tool.name)
                                        put("description", tool.description)
                                        put("parameters", tool.parameters)
                                    },
                                )
                            },
                        )
                    }
                },
            )
        }
    }

    private suspend fun executeStreamOnce(
        request: Request,
        onDelta: (KimiDelta) -> Unit,
    ): KimiCompletion = withContext(ioDispatcher) {
        coroutineContext.ensureActive()
        val call = chatClient.newCall(request)
        val completionHandle = coroutineContext[kotlinx.coroutines.Job]
            ?.invokeOnCompletion { cause -> if (cause != null) call.cancel() }
        try {
            call.execute().use { response ->
                coroutineContext.ensureActive()
                if (!response.isSuccessful) {
                    val errorBody = response.body?.string().orEmpty().take(MAX_ERROR_BODY_CHARS)
                    throw parseHttpError(response.code, errorBody)
                }
                val body = response.body ?: throw KimiSchemaException("Kimi response has no body.")
                val reader = SseEventReader(body.source())
                val accumulator = KimiSseAccumulator(json)
                while (true) {
                    coroutineContext.ensureActive()
                    val payload = reader.nextData() ?: break
                    val delta = accumulator.consumeData(payload)
                    if (delta.content.isNotEmpty() || delta.reasoning.isNotEmpty() || delta.toolCallsChanged) {
                        onDelta(delta)
                    }
                }
                if (!accumulator.done && !accumulator.hasFinishReason) {
                    // A peer/proxy can turn an aborted SSE body into an ordinary EOF. Never accept
                    // that partial round as final (or execute its partial tool calls); route it
                    // through the same bounded transport policy as a SocketException. Check before
                    // complete() so an empty/truncated body cannot be misclassified as a schema error.
                    throw IOException("Kimi stream ended before a finish reason.")
                }
                accumulator.complete()
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: KimiHttpException) {
            throw e
        } catch (e: KimiSchemaException) {
            throw e
        } catch (e: KimiApiException) {
            throw e
        } catch (e: IOException) {
            coroutineContext.ensureActive()
            throw e
        } finally {
            completionHandle?.dispose()
        }
    }

    private suspend fun executeToolRequest(
        apiKey: String,
        url: HttpUrl,
        payload: JsonObject,
        accept: String,
    ): String {
        val request = Request.Builder()
            .url(url)
            .header("Authorization", "Bearer $apiKey")
            .header("Accept", accept)
            .header("Content-Type", "application/json")
            .post(payload.toString().toRequestBody(JSON_MEDIA))
            .build()
        var attempt = 0
        while (true) {
            attempt++
            try {
                val text = withContext(ioDispatcher) {
                    coroutineContext.ensureActive()
                    val call = toolClient.newCall(request)
                    val handle = coroutineContext[kotlinx.coroutines.Job]
                        ?.invokeOnCompletion { cause -> if (cause != null) call.cancel() }
                    try {
                        call.execute().use { response ->
                            coroutineContext.ensureActive()
                            val bodyText = response.body?.string().orEmpty()
                            if (!response.isSuccessful) {
                                throw parseHttpError(
                                    response.code,
                                    bodyText.take(MAX_ERROR_BODY_CHARS),
                                )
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
                return text
            } catch (e: CancellationException) {
                throw e
            } catch (e: IOException) {
                coroutineContext.ensureActive()
                if (attempt >= maxTransportAttempts) {
                    throw KimiTransportException("Kimi request failed: ${e.message ?: e.javaClass.simpleName}", e)
                }
                delay(boundedBackoffMs(attempt))
            }
        }
    }

    private fun validateSearchResponse(raw: String, maxResults: Int): String {
        val root = try {
            json.parseToJsonElement(raw.trim())
        } catch (e: Exception) {
            throw KimiSchemaException("Kimi search response was not valid JSON.", e)
        } as? JsonObject ?: throw KimiSchemaException("Kimi search response must be a JSON object.")
        val results = root["search_results"] as? JsonArray
            ?: throw KimiSchemaException("Kimi search response is missing search_results.")
        val safeResults = buildJsonArray {
            for ((index, entry) in results.withIndex()) {
                if (index >= maxResults) break
                val item = entry as? JsonObject
                    ?: throw KimiSchemaException("Kimi search result $index must be an object.")
                add(sanitizeSearchResult(item, index))
            }
        }
        return buildJsonObject { put("search_results", safeResults) }.toString()
    }

    private fun sanitizeSearchResult(item: JsonObject, index: Int): JsonObject = buildJsonObject {
        for ((key, value) in item) {
            if (value is kotlinx.serialization.json.JsonNull) continue
            val primitive = value as? JsonPrimitive
                ?: throw KimiSchemaException("Kimi search result $index field '$key' must be scalar.")
            if (key in SEARCH_STRING_FIELDS && !primitive.isString) {
                throw KimiSchemaException("Kimi search result $index field '$key' must be a string.")
            }
            put(key, primitive)
        }
    }

    private fun capJsonResult(raw: String): String {
        val trimmed = raw.trim()
        if (trimmed.isEmpty()) {
            return buildJsonObject { put("result", "") }.toString()
        }
        val encoded = try {
            val element = json.parseToJsonElement(trimmed)
            json.encodeToString(JsonElement.serializer(), element)
        } catch (_: Exception) {
            buildJsonObject { put("result", trimmed.take(MAX_TOOL_RESULT_CHARS)) }.toString()
        }
        if (encoded.length <= MAX_TOOL_RESULT_CHARS) return encoded
        return buildJsonObject {
            put("truncated", true)
            put("content", encoded.take(MAX_TOOL_RESULT_CHARS))
        }.toString()
    }

    private fun parseHttpError(status: Int, body: String): KimiHttpException {
        val parsed = runCatching { json.parseToJsonElement(body) as? JsonObject }.getOrNull()
        val error = parsed?.get("error") as? JsonObject
        val code = (error?.get("code") as? JsonPrimitive)?.takeIf { it.isString }?.content
        val message = (error?.get("message") as? JsonPrimitive)?.takeIf { it.isString }?.content
            ?: (parsed?.get("message") as? JsonPrimitive)?.takeIf { it.isString }?.content
            ?: body.trim().take(300).ifBlank { "HTTP $status" }
        return KimiHttpException(status, code, message)
    }

    private fun boundedBackoffMs(attempt: Int): Long {
        val multiplier = 1L shl (attempt - 1).coerceIn(0, 3)
        return (retryBaseDelayMs * multiplier).coerceAtMost(MAX_BACKOFF_MS)
    }

    companion object {
        private val JSON_MEDIA = "application/json; charset=utf-8".toMediaType()
        private const val MAX_ERROR_BODY_CHARS = 8192
        private const val MAX_SEARCH_QUERY_CHARS = 512
        private const val MAX_SEARCH_COUNT = 6
        private const val MAX_FETCH_URL_CHARS = 2048
        private val SEARCH_STRING_FIELDS = setOf(
            "title",
            "url",
            "link",
            "content",
            "snippet",
            "summary",
            "text",
            "published_time",
            "date",
            "site_name",
            "source",
        )
        const val MAX_TOOL_RESULT_CHARS = 64_000
        private const val MAX_BACKOFF_MS = 4_000L

        val DefaultJson: Json = Json {
            ignoreUnknownKeys = true
            isLenient = true
            encodeDefaults = true
            explicitNulls = false
        }

        fun create(): KimiClient = KimiClient(
            baseClient = OkHttpClient.Builder().build(),
            chatUrl = KIMI_CHAT_ENDPOINT.toHttpUrl(),
            searchUrl = KIMI_SEARCH_ENDPOINT.toHttpUrl(),
            fetchUrl = KIMI_FETCH_ENDPOINT.toHttpUrl(),
        )
    }
}
