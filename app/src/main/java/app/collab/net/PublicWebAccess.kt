package app.collab.net

import app.collab.model.ProviderException
import app.collab.model.ProviderTransportException
import app.collab.provider.ProviderCatalog
import java.io.IOException
import java.util.UUID
import java.util.concurrent.TimeUnit
import kotlin.coroutines.coroutineContext
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.Json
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
 * Keyless public web access used by providers without their own search/fetch service
 * (OpenCode Go):
 * - Search runs the primary Parallel and Exa public MCP engines concurrently and merges results
 *   by cross-engine consensus. Keenable's public JSON endpoint is tried only when both primary
 *   engines return nothing; it is per-IP rate limited and has no account or SLA.
 * - Fetch requests the page directly with private-network URLs refused and renders readable text
 *   locally (no third-party fetch proxy).
 */
class PublicWebAccess internal constructor(
    baseClient: OkHttpClient,
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
    private val retryBaseDelayMs: Long = 500L,
    private val maxTransportAttempts: Int = 3,
    private val searchSoftDeadlineMs: Long = 5_000L,
    private val searchHardDeadlineMs: Long = 20_000L,
    private val searchRequestTimeoutMs: Long = 20_000L,
    private val readTimeoutMs: Long = 120_000L,
    private val connectTimeoutMs: Long = 30_000L,
    private val maxReadBytes: Int = 2_000_000,
    private val json: Json = DefaultJson,
) : ProviderWebAccess {
    private val httpClient: OkHttpClient = baseClient.newBuilder()
        .followRedirects(false)
        .followSslRedirects(false)
        .connectTimeout(connectTimeoutMs, TimeUnit.MILLISECONDS)
        .writeTimeout(30_000, TimeUnit.MILLISECONDS)
        .readTimeout(readTimeoutMs, TimeUnit.MILLISECONDS)
        .callTimeout(0, TimeUnit.MILLISECONDS)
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
        val requested = clampWebCount(count)
        val results = withTransportRetry { searchOnce(cleaned, requested) }
        return shapeWebSearchResults(results, needContent)
    }

    override suspend fun fetch(apiKey: String, url: String): String {
        val target = readableUrl(url)
        val page = withTransportRetry { fetchPublicPage(target) }
        return shapeWebPage(page.title, page.content)
    }

    private suspend fun searchOnce(query: String, requested: Int): List<RawWebResult> {
        val limit = minOf(10, maxOf(requested, 6))
        val primary = runEngines(
            listOf(
                { searchParallel(query) },
                { searchExa(query, limit) },
            ),
        )
        val primaryAnswered = primary.results.any { it != null }
        val merged = mergeSearchResults(primary.results, requested)
        if (merged.isNotEmpty()) return merged

        val failures = primary.failures.toMutableList()
        var keenableAnswered = false
        var keenableResults: List<RawWebResult> = emptyList()
        try {
            keenableResults = searchKeenable(query, limit)
            keenableAnswered = true
        } catch (e: CancellationException) {
            throw e
        } catch (e: Throwable) {
            failures += e
        }
        if (keenableResults.isNotEmpty()) {
            return mergeSearchResults(primary.results + listOf(keenableResults), requested)
        }
        if (primaryAnswered || keenableAnswered) return emptyList()
        throw searchFailure(failures)
    }

    private data class SearchOutcome(
        val results: List<List<RawWebResult>?>,
        val failures: List<Throwable>,
    )

    /**
     * Runs engines concurrently and returns once all settle or the soft deadline leaves results;
     * without a usable result it waits up to the hard cap for a straggler. Stragglers are cancelled
     * after the decision so no request outlives the batch.
     */
    private suspend fun runEngines(
        engines: List<suspend () -> List<RawWebResult>>,
    ): SearchOutcome = coroutineScope {
        val results = arrayOfNulls<List<RawWebResult>>(engines.size)
        val failures = mutableListOf<Throwable>()
        val failuresLock = Any()
        val settled = Channel<Unit>(Channel.UNLIMITED)
        val jobs = engines.mapIndexed { index, run ->
            launch {
                try {
                    results[index] = run()
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Throwable) {
                    synchronized(failuresLock) { failures += e }
                } finally {
                    settled.trySend(Unit)
                }
            }
        }
        var settledCount = 0
        withTimeoutOrNull(searchSoftDeadlineMs) {
            while (settledCount < engines.size) {
                settled.receive()
                settledCount++
            }
        }
        val hasUsable = results.any { it != null && it.isNotEmpty() }
        if (settledCount < engines.size && !hasUsable) {
            val remaining = (searchHardDeadlineMs - searchSoftDeadlineMs).coerceAtLeast(0)
            withTimeoutOrNull(remaining) {
                while (settledCount < engines.size) {
                    settled.receive()
                    settledCount++
                }
            }
        }
        jobs.forEach { it.cancel() }
        SearchOutcome(
            results = results.toList(),
            failures = synchronized(failuresLock) { failures.toList() },
        )
    }

    private fun searchFailure(failures: List<Throwable>): Throwable {
        val messages = failures.map { it.message ?: it.javaClass.simpleName }
        if (failures.isNotEmpty() && failures.all { it is ProviderTransportException }) {
            return ProviderTransportException(messages.joinToString("; "))
        }
        val suffix = if (messages.isNotEmpty()) ": ${messages.joinToString("; ")}" else ""
        return ProviderException("Web search failed$suffix")
    }

    private suspend fun <T> withTransportRetry(block: suspend () -> T): T {
        var attempt = 0
        while (true) {
            attempt++
            try {
                return block()
            } catch (e: CancellationException) {
                throw e
            } catch (e: ProviderTransportException) {
                if (attempt >= maxTransportAttempts) throw e
                delay(boundedBackoffMs(attempt, retryBaseDelayMs))
            }
        }
    }

    private suspend fun searchParallel(query: String): List<RawWebResult> {
        val output = callMcpTool(
            label = "Parallel MCP",
            url = PARALLEL_MCP_URL,
            tool = "web_search",
            arguments = buildJsonObject {
                put("objective", query)
                put(
                    "search_queries",
                    buildJsonArray { add(JsonPrimitive(query)) },
                )
            },
            headers = mapOf("User-Agent" to ProviderCatalog.USER_AGENT),
        )
        return parseParallelMcpOutput(output)
    }

    private suspend fun searchExa(query: String, count: Int): List<RawWebResult> {
        val output = callMcpTool(
            label = "Exa MCP",
            url = EXA_MCP_URL,
            tool = "web_search_exa",
            arguments = buildJsonObject {
                put("query", query)
                put("numResults", count)
            },
            headers = mapOf("x-exa-source" to EXA_SOURCE),
        )
        return parseExaMcpOutput(output)
    }

    private suspend fun searchKeenable(query: String, count: Int): List<RawWebResult> {
        val response = postJson(
            url = KEENABLE_PUBLIC_SEARCH_URL,
            headers = mapOf(
                "Accept" to "application/json",
                "X-Keenable-Title" to KEENABLE_APP_TITLE,
            ),
            body = buildJsonObject {
                put("query", query)
                put("max_results", count)
            },
            label = "Public search",
        )
        if (response.status !in 200..299) {
            throw ProviderException(
                responseErrorMessage(
                    response.bodyText,
                    "Public search failed (${response.status})",
                ),
            )
        }
        val payload = runCatching { json.parseToJsonElement(response.bodyText) }.getOrNull()
        return parseKeenableSearch(payload)
    }

    private suspend fun callMcpTool(
        label: String,
        url: String,
        tool: String,
        arguments: JsonObject,
        headers: Map<String, String>,
    ): McpToolOutput {
        val requestId = UUID.randomUUID().toString().replace("-", "").take(12)
        val body = buildJsonObject {
            put("jsonrpc", "2.0")
            put("id", requestId)
            put("method", "tools/call")
            put(
                "params",
                buildJsonObject {
                    put("name", tool)
                    put("arguments", arguments)
                },
            )
        }
        val response = postJson(
            url = url,
            headers = mapOf("Accept" to MCP_ACCEPT) + headers,
            body = body,
            label = label,
        )
        if (response.status !in 200..299) {
            throw ProviderException(
                responseErrorMessage(
                    response.bodyText,
                    "$label request failed (${response.status})",
                ),
            )
        }
        return decodeMcpToolOutput(response.bodyText, requestId, label)
    }

    private data class WebResponse(
        val status: Int,
        val contentType: String?,
        val location: String?,
        val bodyText: String,
    )

    private class BodyTooLargeException : Exception()

    private suspend fun postJson(
        url: String,
        headers: Map<String, String>,
        body: JsonObject,
        label: String,
    ): WebResponse {
        val builder = Request.Builder()
            .url(url)
            .header("Content-Type", "application/json")
            .post(body.toString().toRequestBody(JSON_MEDIA))
        for ((key, value) in headers) builder.header(key, value)
        return execute(
            request = builder.build(),
            label = label,
            timeoutMs = searchRequestTimeoutMs,
            tooLargeMessage = "Response is too large",
        )
    }

    private suspend fun execute(
        request: Request,
        label: String,
        timeoutMs: Long,
        tooLargeMessage: String,
    ): WebResponse = withContext(ioDispatcher) {
        coroutineContext.ensureActive()
        val call = httpClient.newCall(request)
        call.timeout().timeout(timeoutMs, TimeUnit.MILLISECONDS)
        val handle = coroutineContext[Job]?.invokeOnCompletion { cause ->
            if (cause != null) call.cancel()
        }
        try {
            call.execute().use { response ->
                coroutineContext.ensureActive()
                val bytes = try {
                    readBounded(response.body)
                } catch (_: BodyTooLargeException) {
                    throw ProviderException(tooLargeMessage)
                }
                val charset = response.body?.contentType()?.charset(Charsets.UTF_8) ?: Charsets.UTF_8
                WebResponse(
                    status = response.code,
                    contentType = response.header("Content-Type"),
                    location = response.header("Location"),
                    bodyText = bytes.toString(charset),
                )
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: ProviderException) {
            throw e
        } catch (e: IOException) {
            coroutineContext.ensureActive()
            throw ProviderTransportException(
                "$label request failed: ${e.message ?: e.javaClass.simpleName}",
                e,
            )
        } finally {
            handle?.dispose()
        }
    }

    private fun readBounded(body: okhttp3.ResponseBody?): ByteArray {
        if (body == null) return ByteArray(0)
        val input = body.byteStream()
        val out = java.io.ByteArrayOutputStream()
        val buffer = ByteArray(16 * 1024)
        var total = 0
        while (true) {
            val remaining = maxReadBytes + 1 - total
            if (remaining <= 0) break
            val read = input.read(buffer, 0, minOf(buffer.size, remaining))
            if (read < 0) break
            out.write(buffer, 0, read)
            total += read
        }
        val bytes = out.toByteArray()
        if (bytes.size > maxReadBytes) throw BodyTooLargeException()
        return bytes
    }

    private fun responseErrorMessage(body: String, fallback: String): String {
        val payload = runCatching { json.parseToJsonElement(body) }.getOrNull() as? JsonObject
        val error = payload?.get("error") as? JsonObject
        val errorMessage = (error?.get("message") as? JsonPrimitive)
            ?.takeIf { it.isString }?.content
        val topMessage = (payload?.get("message") as? JsonPrimitive)
            ?.takeIf { it.isString }?.content
        return errorMessage?.takeIf { it.isNotBlank() }
            ?: topMessage?.takeIf { it.isNotBlank() }
            ?: fallback
    }

    private suspend fun fetchPublicPage(startUrl: String): ReadablePage {
        var current = startUrl.toHttpUrl()
        var redirects = 0
        while (true) {
            val response = execute(
                request = Request.Builder()
                    .url(current)
                    .header(
                        "Accept",
                        "text/html,application/xhtml+xml,text/plain,application/json;q=0.9,text/*;q=0.8,*/*;q=0.5",
                    )
                    .header("User-Agent", PUBLIC_WEB_USER_AGENT)
                    .get()
                    .build(),
                label = "Page",
                timeoutMs = readTimeoutMs,
                tooLargeMessage = "Page is too large to read",
            )
            if (response.status in 300..399) {
                if (++redirects > MAX_REDIRECTS) throw ProviderException("Too many redirects")
                val location = response.location?.takeIf { it.isNotBlank() }
                    ?: throw ProviderException("Page request failed (${response.status})")
                val resolved = current.resolve(location)?.toString()
                    ?: throw ProviderException("Page redirect URL is not valid")
                current = readableUrl(resolved).toHttpUrl()
                continue
            }
            if (response.status !in 200..299) {
                throw ProviderException("Page request failed (${response.status})")
            }
            val contentType = response.contentType
                ?.substringBefore(';')
                ?.trim()
                ?.lowercase()
                .orEmpty()
            val raw = response.bodyText
            if (contentType == "text/html" ||
                contentType == "application/xhtml+xml" ||
                (contentType.isEmpty() && Regex("<html|<body|<!doctype", RegexOption.IGNORE_CASE).containsMatchIn(raw))
            ) {
                return extractReadableHtml(raw, current.toString())
            }
            if (contentType.startsWith("text/") ||
                contentType == "application/json" ||
                contentType == "application/xml"
            ) {
                return ReadablePage("", raw)
            }
            throw ProviderException(
                "Cannot read this URL (${contentType.ifEmpty { "unknown content type" }})",
            )
        }
    }

    companion object {
        private const val PARALLEL_MCP_URL = "https://mcp.parallel.ai/mcp"
        private const val EXA_MCP_URL = "https://mcp.exa.ai/mcp?tools=web_search_exa"
        private const val EXA_SOURCE = "KaiwuCraft"
        private const val KEENABLE_PUBLIC_SEARCH_URL = "https://api.keenable.ai/v1/search/public"
        private const val KEENABLE_APP_TITLE = "KaiwuCraft"
        private const val MCP_ACCEPT = "application/json, text/event-stream"
        private const val PUBLIC_WEB_USER_AGENT =
            "Mozilla/5.0 (Linux; Android 14; Mobile) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/140.0.0.0 Mobile Safari/537.36"
        private const val MAX_SEARCH_QUERY_CHARS = 512
        private const val MAX_SEARCH_COUNT = 6
        private const val MAX_REDIRECTS = 5
        private val JSON_MEDIA = "application/json; charset=utf-8".toMediaType()

        val DefaultJson: Json = Json {
            ignoreUnknownKeys = true
            isLenient = true
            encodeDefaults = true
            explicitNulls = false
        }

        private val IPV4_RE = Regex("^(\\d{1,3})\\.(\\d{1,3})\\.(\\d{1,3})\\.(\\d{1,3})$")

        /** True for localhost, loopback, RFC1918, CGNAT, link-local and IPv6 ULA/link-local hosts. */
        internal fun isPrivateHost(hostname: String): Boolean {
            val host = hostname.lowercase().trim('[', ']')
            if (host == "localhost" || host.endsWith(".localhost") || host.endsWith(".local")) {
                return true
            }
            if (host.contains(':')) {
                if (host == "::1" || host.startsWith("fc") || host.startsWith("fd") || host.startsWith("fe80")) {
                    return true
                }
            }
            val match = IPV4_RE.matchEntire(host) ?: return false
            val a = match.groupValues[1].toIntOrNull() ?: return false
            val b = match.groupValues[2].toIntOrNull() ?: return false
            return a == 0 || a == 10 || a == 127 ||
                (a == 100 && b in 64..127) ||
                (a == 169 && b == 254) ||
                (a == 172 && b in 16..31) ||
                (a == 192 && b == 168)
        }

        /** Validates an http(s) URL and refuses local/private targets before any request. */
        internal fun readableUrl(raw: String): String {
            val value = raw.trim()
            val uri = try {
                java.net.URI(value)
            } catch (_: Exception) {
                throw IllegalArgumentException("URL is not valid")
            }
            val scheme = uri.scheme?.lowercase().orEmpty()
            if (scheme != "http" && scheme != "https") {
                throw IllegalArgumentException("Only http(s) URLs can be read")
            }
            val uriHost = uri.host?.trim('[', ']').orEmpty()
            if (isPrivateHost(uriHost)) {
                throw IllegalArgumentException("Local and private network URLs cannot be read")
            }
            val url = value.toHttpUrlOrNull()
                ?: throw IllegalArgumentException("URL is not valid")
            if (url.scheme != "http" && url.scheme != "https") {
                throw IllegalArgumentException("Only http(s) URLs can be read")
            }
            if (isPrivateHost(url.host)) {
                throw IllegalArgumentException("Local and private network URLs cannot be read")
            }
            return url.toString()
        }
    }
}
