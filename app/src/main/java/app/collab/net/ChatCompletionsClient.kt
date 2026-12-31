package app.collab.net

import app.collab.model.ModelCompletion
import app.collab.model.ModelDelta
import app.collab.model.ProviderApiException
import app.collab.model.ProviderHttpException
import app.collab.model.ProviderSchemaException
import app.collab.model.ProviderTransportException
import app.collab.model.ToolSpec
import app.collab.provider.ModelSpec
import app.collab.provider.ProviderQuota
import app.collab.provider.ProviderSpec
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
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody

/**
 * Shared OpenAI-compatible Chat Completions client bound to one allowlisted [ProviderSpec]. The
 * provider decides endpoint, identity/session headers, and tool-call compatibility; each request
 * passes an allowlisted [ModelSpec] that supplies the wire model id.
 *
 * Transport failures retry with bounded backoff only before visible answer content arrives;
 * reasoning/tool fragments stay attempt-local and never trigger retries or tool execution.
 */
class ChatCompletionsClient internal constructor(
    private val provider: ProviderSpec,
    baseClient: OkHttpClient,
    private val chatUrl: HttpUrl = provider.chatEndpoint.toHttpUrl(),
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
    private val retryBaseDelayMs: Long = 500L,
    private val maxTransportAttempts: Int = 3,
    private val json: Json = DefaultJson,
    private val onQuota: ((ProviderQuota) -> Unit)? = null,
) {
    private val chatClient: OkHttpClient = baseClient.newBuilder()
        .connectTimeout(15, TimeUnit.SECONDS)
        .writeTimeout(30, TimeUnit.SECONDS)
        .readTimeout(90, TimeUnit.SECONDS)
        .callTimeout(300, TimeUnit.SECONDS)
        .build()

    suspend fun streamChat(
        model: ModelSpec,
        apiKey: String,
        sessionId: String,
        messages: JsonArray,
        tools: List<ToolSpec>,
        reasoningEffort: String,
        onDelta: (ModelDelta) -> Unit,
    ): ModelCompletion {
        require(model.providerId == provider.id) {
            "Model ${model.key} does not belong to provider ${provider.id}."
        }
        val payload = buildChatPayload(model, messages, tools, reasoningEffort)
        val requestBuilder = Request.Builder()
            .url(chatUrl)
            .header("Authorization", "Bearer $apiKey")
            .header("Accept", "text/event-stream")
            .header("Content-Type", "application/json")
            .header("User-Agent", provider.userAgent)
            .post(payload.toString().toRequestBody(JSON_MEDIA))
        provider.sessionHeader?.let { header ->
            require(sessionId.isNotBlank()) { "${provider.name} requires a session id." }
            requestBuilder.header(header, sessionId)
        }
        val request = requestBuilder.build()
        var receivedContent = false
        var attempt = 0
        while (true) {
            attempt++
            try {
                return executeStreamOnce(request) { delta ->
                    if (delta.content.isNotEmpty()) {
                        receivedContent = true
                        // Production consumers receive visible content only. Reasoning/tool deltas
                        // stay inside this attempt's accumulator and are discarded on retry.
                        onDelta(ModelDelta(content = delta.content))
                    }
                }
            } catch (e: CancellationException) {
                // New prompts intentionally cancel the in-flight call. OkHttp may report that as
                // an IOException, but it must never become a retry or a visible network failure.
                throw e
            } catch (e: IOException) {
                coroutineContext.ensureActive()
                if (receivedContent || attempt >= maxTransportAttempts) {
                    throw ProviderTransportException(
                        "${provider.name} connection failed: ${e.message ?: e.javaClass.simpleName}",
                        e,
                    )
                }
                delay(boundedBackoffMs(attempt, retryBaseDelayMs))
            }
        }
    }

    suspend fun testApiKey(model: ModelSpec, apiKey: String, sessionId: String) {
        val messages = buildJsonArray {
            add(
                buildJsonObject {
                    put("role", "user")
                    put("content", "Reply with OK.")
                },
            )
        }
        streamChat(
            model = model,
            apiKey = apiKey,
            sessionId = sessionId,
            messages = messages,
            tools = emptyList(),
            reasoningEffort = "low",
            onDelta = {},
        )
    }

    private fun buildChatPayload(
        model: ModelSpec,
        messages: JsonArray,
        tools: List<ToolSpec>,
        reasoningEffort: String,
    ): JsonObject = buildJsonObject {
        put("model", model.modelId)
        put("messages", messages)
        put("stream", true)
        put(
            "stream_options",
            buildJsonObject { put("include_usage", true) },
        )
        put("reasoning_effort", reasoningEffort)
        if (tools.isNotEmpty()) {
            if (provider.supportsToolChoice) put("tool_choice", "auto")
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
        onDelta: (ModelDelta) -> Unit,
    ): ModelCompletion = withContext(ioDispatcher) {
        coroutineContext.ensureActive()
        val call = chatClient.newCall(request)
        val completionHandle = coroutineContext[Job]?.invokeOnCompletion { cause ->
            if (cause != null) call.cancel()
        }
        try {
            call.execute().use { response ->
                coroutineContext.ensureActive()
                captureQuota(response.headers)
                if (!response.isSuccessful) {
                    val errorBody = response.body?.let { body ->
                        val buffer = okio.Buffer()
                        body.source().read(buffer, MAX_ERROR_BODY_CHARS.toLong())
                        buffer.readUtf8()
                    }.orEmpty()
                    throw parseProviderHttpError(json, response.code, errorBody)
                }
                val body = response.body
                    ?: throw ProviderSchemaException("${provider.name} response has no body.")
                val reader = SseEventReader(body.source())
                val accumulator = ChatSseAccumulator(json)
                while (true) {
                    coroutineContext.ensureActive()
                    val payload = reader.nextData() ?: break
                    val delta = accumulator.consumeData(payload)
                    if (delta.content.isNotEmpty() || delta.reasoning.isNotEmpty() || delta.toolCallsChanged) {
                        onDelta(delta)
                    }
                }
                if (!accumulator.hasFinishReason) {
                    // A peer/proxy can turn an aborted SSE body into an ordinary EOF. Never accept
                    // that partial round as final (or execute its partial tool calls); route it
                    // through the same bounded transport policy as a SocketException.
                    throw IOException("${provider.name} stream ended before a finish reason.")
                }
                return@withContext accumulator.complete()
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: ProviderHttpException) {
            throw e
        } catch (e: ProviderSchemaException) {
            throw e
        } catch (e: ProviderApiException) {
            throw e
        } catch (e: IOException) {
            coroutineContext.ensureActive()
            throw e
        } finally {
            completionHandle?.dispose()
        }
    }

    private fun captureQuota(headers: okhttp3.Headers) {
        val sink = onQuota ?: return
        val values = HashMap<String, String>()
        for (index in 0 until headers.size) {
            values.putIfAbsent(headers.name(index), headers.value(index))
        }
        val quota = ProviderQuota.parse(provider.id, values)
        if (!quota.isEmpty) sink(quota)
    }

    companion object {
        private val JSON_MEDIA = "application/json; charset=utf-8".toMediaType()

        val DefaultJson: Json = Json {
            ignoreUnknownKeys = true
            isLenient = true
            encodeDefaults = true
            explicitNulls = false
        }
    }
}
