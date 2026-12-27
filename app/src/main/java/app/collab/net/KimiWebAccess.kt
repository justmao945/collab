package app.collab.net

import app.collab.model.ProviderHttpException
import app.collab.model.ProviderSchemaException
import app.collab.model.ProviderTransportException
import app.collab.provider.ProviderCatalog
import java.io.IOException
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
import kotlinx.serialization.json.put
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody

/**
 * Kimi Code's own web services:
 * - Search: POST /coding/v1/search with `{text_query, search_mode, links_num}`.
 * - Fetch: POST /coding/v1/fetch with `{url}` and `Accept: text/markdown`.
 *
 * Both endpoints are fixed: no search-result URL or stored setting can redirect the Kimi key.
 */
class KimiWebAccess internal constructor(
    baseClient: OkHttpClient,
    private val searchUrl: HttpUrl = ProviderCatalog.KIMI_SEARCH_ENDPOINT.toHttpUrl(),
    private val fetchUrl: HttpUrl = ProviderCatalog.KIMI_FETCH_ENDPOINT.toHttpUrl(),
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
    private val retryBaseDelayMs: Long = 500L,
    private val maxTransportAttempts: Int = 3,
    private val json: Json = DefaultJson,
    private val userAgent: String = ProviderCatalog.USER_AGENT,
) : ProviderWebAccess {
    private val toolClient: OkHttpClient = baseClient.newBuilder()
        .connectTimeout(15, TimeUnit.SECONDS)
        .writeTimeout(15, TimeUnit.SECONDS)
        .readTimeout(30, TimeUnit.SECONDS)
        .callTimeout(45, TimeUnit.SECONDS)
        .build()

    override suspend fun search(
        apiKey: String,
        query: String,
        count: Int,
        needContent: Boolean,
    ): String {
        val cleaned = query.trim()
        require(cleaned.isNotEmpty() && cleaned.length <= MAX_SEARCH_QUERY_CHARS) {
            "Invalid search query"
        }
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
        require(parsed.scheme == "http" || parsed.scheme == "https") {
            "Only http(s) URLs can be fetched"
        }
        require(url.length <= MAX_FETCH_URL_CHARS) { "Fetch URL is too long" }
        val body = buildJsonObject { put("url", url) }
        return capJsonResult(
            executeToolRequest(apiKey, fetchUrl, body, accept = "text/markdown"),
        )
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
            .header("User-Agent", userAgent)
            .post(payload.toString().toRequestBody(JSON_MEDIA))
            .build()
        var attempt = 0
        while (true) {
            attempt++
            try {
                return withContext(ioDispatcher) {
                    coroutineContext.ensureActive()
                    val call = toolClient.newCall(request)
                    val handle = coroutineContext[Job]?.invokeOnCompletion { cause ->
                        if (cause != null) call.cancel()
                    }
                    try {
                        call.execute().use { response ->
                            coroutineContext.ensureActive()
                            val bodyText = response.body?.string().orEmpty()
                            if (!response.isSuccessful) {
                                throw parseProviderHttpError(
                                    json,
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
            } catch (e: CancellationException) {
                throw e
            } catch (e: IOException) {
                coroutineContext.ensureActive()
                if (attempt >= maxTransportAttempts) {
                    throw ProviderTransportException(
                        "Provider request failed: ${e.message ?: e.javaClass.simpleName}",
                        e,
                    )
                }
                delay(boundedBackoffMs(attempt, retryBaseDelayMs))
            }
        }
    }

    private fun validateSearchResponse(raw: String, maxResults: Int): String {
        val root = try {
            json.parseToJsonElement(raw.trim())
        } catch (e: Exception) {
            throw ProviderSchemaException("Search response was not valid JSON.", e)
        } as? JsonObject ?: throw ProviderSchemaException("Search response must be a JSON object.")
        val results = root["search_results"] as? JsonArray
            ?: throw ProviderSchemaException("Search response is missing search_results.")
        val safeResults = buildJsonArray {
            for ((index, entry) in results.withIndex()) {
                if (index >= maxResults) break
                val item = entry as? JsonObject
                    ?: throw ProviderSchemaException("Search result $index must be an object.")
                add(sanitizeSearchResult(item, index))
            }
        }
        return buildJsonObject { put("search_results", safeResults) }.toString()
    }

    private fun sanitizeSearchResult(item: JsonObject, index: Int): JsonObject = buildJsonObject {
        for ((key, value) in item) {
            if (value is JsonNull) continue
            val primitive = value as? JsonPrimitive
                ?: throw ProviderSchemaException("Search result $index field '$key' must be scalar.")
            if (key in SEARCH_STRING_FIELDS && !primitive.isString) {
                throw ProviderSchemaException("Search result $index field '$key' must be a string.")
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

    companion object {
        private val JSON_MEDIA = "application/json; charset=utf-8".toMediaType()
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

        val DefaultJson: Json = Json {
            ignoreUnknownKeys = true
            isLenient = true
            encodeDefaults = true
            explicitNulls = false
        }
    }
}
