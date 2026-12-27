package app.collab.net

import app.collab.model.ProviderHttpException
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

/** Shared bounds and error parsing for the fixed Director provider endpoints. */
const val MAX_ERROR_BODY_CHARS = 8192
const val MAX_TOOL_RESULT_CHARS = 64_000
const val MAX_PROVIDER_BACKOFF_MS = 4_000L

fun boundedBackoffMs(attempt: Int, baseDelayMs: Long): Long {
    val multiplier = 1L shl (attempt - 1).coerceIn(0, 3)
    return (baseDelayMs * multiplier).coerceAtMost(MAX_PROVIDER_BACKOFF_MS)
}

fun parseProviderHttpError(json: Json, status: Int, body: String): ProviderHttpException {
    val parsed = runCatching { json.parseToJsonElement(body) as? JsonObject }.getOrNull()
    val error = parsed?.get("error") as? JsonObject
    val code = (error?.get("code") as? JsonPrimitive)?.takeIf { it.isString }?.content
    val message = (error?.get("message") as? JsonPrimitive)?.takeIf { it.isString }?.content
        ?: (parsed?.get("message") as? JsonPrimitive)?.takeIf { it.isString }?.content
        ?: body.trim().take(300).ifBlank { "HTTP $status" }
    return ProviderHttpException(status, code, message)
}
