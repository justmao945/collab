package app.collab.net

import app.collab.provider.ProviderCatalog
import app.collab.provider.ProviderSpec
import app.collab.provider.ProviderUsage
import app.collab.provider.ProviderUsageException
import app.collab.provider.ProviderUsageParser
import java.io.IOException
import java.util.concurrent.TimeUnit
import kotlin.coroutines.coroutineContext
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.ResponseBody

/**
 * Fixed-endpoint account usage/quota client for provider detail. Uses the saved credential as a
 * Bearer token on the allowlisted provider usage URL only, refuses redirects, bounds responses,
 * and never includes the raw key in error messages.
 */
class ProviderUsageClient internal constructor(
    baseClient: OkHttpClient,
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
    private val endpointFor: (ProviderSpec) -> HttpUrl = { provider ->
        provider.usageEndpoint?.toHttpUrl()
            ?: throw ProviderUsageException("${provider.name} does not report usage limits")
    },
    private val json: Json = DefaultJson,
) {
    private val client: OkHttpClient = baseClient.newBuilder()
        .followRedirects(false)
        .followSslRedirects(false)
        .connectTimeout(ConnectTimeoutSeconds, TimeUnit.SECONDS)
        .readTimeout(ReadTimeoutSeconds, TimeUnit.SECONDS)
        .build()

    suspend fun fetchUsage(providerId: String, apiKey: String): ProviderUsage {
        val provider = ProviderCatalog.require(providerId)
        val key = apiKey.trim()
        if (key.isEmpty()) {
            throw ProviderUsageException("Add an API key to see usage limits")
        }
        val endpoint = endpointFor(provider)
        val request = Request.Builder()
            .url(endpoint)
            .get()
            .header("Accept", "application/json")
            .header("Authorization", "Bearer $key")
            .header("User-Agent", provider.userAgent)
            .build()
        val raw = withContext(ioDispatcher) { execute(request, key) }
        return try {
            ProviderUsageParser.parse(provider.id, raw)
        } catch (e: ProviderUsageException) {
            throw ProviderUsageException(sanitizeKey(e.message.orEmpty(), key))
        }
    }

    private suspend fun execute(request: Request, key: String): String {
        coroutineContext.ensureActive()
        val call = client.newCall(request)
        val completionHandle = coroutineContext[Job]?.invokeOnCompletion { cause ->
            if (cause != null) call.cancel()
        }
        try {
            call.execute().use { response ->
                coroutineContext.ensureActive()
                if (!response.isSuccessful) {
                    val errorMessage = parseErrorMessage(response.code, response.body)
                    throw ProviderUsageException(sanitizeKey(errorMessage, key), response.code)
                }
                val body = response.body
                    ?: throw ProviderUsageException("Usage response was empty")
                val text = readBounded(body, MaxSuccessBodyBytes)
                if (text.isBlank()) throw ProviderUsageException("Usage response was empty")
                return text
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: ProviderUsageException) {
            throw e
        } catch (e: IOException) {
            coroutineContext.ensureActive()
            val detail = e.message?.trim().orEmpty()
            val message = if (detail.isEmpty()) "Usage request failed" else "Usage request failed: $detail"
            throw ProviderUsageException(sanitizeKey(message, key))
        } finally {
            completionHandle?.dispose()
        }
    }

    private fun parseErrorMessage(status: Int, body: ResponseBody?): String {
        if (body != null) {
            val raw = runCatching {
                val source = body.source()
                if (source.request(MaxErrorBodyBytes)) source.buffer.readUtf8() else source.readUtf8()
            }.getOrNull().orEmpty().trim()
            if (raw.isNotEmpty()) {
                runCatching { json.parseToJsonElement(raw) as? JsonObject }.getOrNull()?.let { root ->
                    val errorObject = root["error"] as? JsonObject
                    val errorMessage = (errorObject?.get("message") as? JsonPrimitive)
                        ?.takeIf { it.isString }
                        ?.content
                    val rootMessage = (root["message"] as? JsonPrimitive)
                        ?.takeIf { it.isString }
                        ?.content
                    val message = errorMessage?.trim().orEmpty().ifEmpty { rootMessage?.trim().orEmpty() }
                    if (message.isNotEmpty()) return message.take(MaxErrorMessageChars)
                }
            }
        }
        return "Usage request failed ($status)"
    }

    private fun readBounded(body: ResponseBody, maxBytes: Int): String {
        val source = body.source()
        if (!source.request((maxBytes + 1).toLong())) {
            return source.readUtf8()
        }
        if (source.buffer.size > maxBytes) {
            throw ProviderUsageException("Usage response was too large")
        }
        return source.readUtf8()
    }

    private fun sanitizeKey(message: String, key: String): String {
        if (key.isEmpty()) return message
        return message.replace(key, "[redacted]").take(MaxErrorMessageChars)
    }

    companion object {
        private const val ConnectTimeoutSeconds = 10L
        private const val ReadTimeoutSeconds = 15L
        private const val MaxSuccessBodyBytes = 256 * 1024
        private const val MaxErrorBodyBytes = 8192L
        private const val MaxErrorMessageChars = 400

        val DefaultJson: Json = Json {
            ignoreUnknownKeys = true
            isLenient = true
            encodeDefaults = true
            explicitNulls = false
        }
    }
}
