package app.collab.schedule

import app.collab.data.MemoryCandidate
import app.collab.data.MemoryEntry
import app.collab.data.MemoryKinds
import app.collab.data.MemoryPutStatus
import app.collab.data.MemoryStore
import app.collab.model.ModelToolCall
import kotlinx.coroutines.CancellationException
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.put

internal data class ConsolidationEffect(
    val mergeSucceeded: Boolean = false,
    val removedKeys: Int = 0,
    val writeSucceeded: Boolean = false,
    val forgotten: Int = 0,
    val inspected: Boolean = false,
)

internal data class ConsolidationToolExecution(
    val resultJson: String,
    val effect: ConsolidationEffect = ConsolidationEffect(),
)

/** Scoped list/search/merge/write/forget dispatch for the standalone consolidation agent. */
internal class MemoryConsolidationToolExecutor(private val memory: MemoryStore) {
    private val json = Json {
        ignoreUnknownKeys = true
        isLenient = true
    }

    suspend fun execute(call: ModelToolCall): ConsolidationToolExecution {
        val args = parseObject(call.arguments) ?: return error("invalid_arguments")
        val action = args.stringArg("action")?.trim()?.takeIf { it.isNotEmpty() }
            ?: return error("action_required")
        return try {
            when (action) {
                "list" -> list(args)
                "search" -> search(args)
                "merge" -> merge(args)
                "write" -> write(args)
                "forget" -> forget(args)
                else -> error("unsupported_action")
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            error("tool_failed")
        }
    }

    private suspend fun list(args: JsonObject): ConsolidationToolExecution {
        val scope = args.scopeArg()
        if (scope == null) {
            val counts = memory.scopeCounts()
            val payload = buildJsonObject {
                put("ok", true)
                put(
                    "scopes",
                    buildJsonObject {
                        counts.forEach { (name, count) -> put(name, count) }
                    },
                )
            }.toString()
            return ConsolidationToolExecution(capAgentToolResult(payload))
        }
        val limit = (args.intArg("limit") ?: MemoryStore.MAX_SCOPE_PAGE)
            .coerceIn(1, MemoryStore.MAX_SCOPE_PAGE)
        val offset = (args.intArg("offset") ?: 0).coerceAtLeast(0)
        val entries = memory.pageInScope(projectIdForScope(scope), offset, limit)
        val (items, truncated) = itemsArray(entries)
        val payload = buildJsonObject {
            put("ok", true)
            put("scope", scope)
            put("items", items)
            put("returned", items.size)
            put("offset", offset)
            if (truncated) put("truncated", true)
        }.toString()
        return ConsolidationToolExecution(
            resultJson = capAgentToolResult(payload),
            effect = ConsolidationEffect(inspected = true),
        )
    }

    private suspend fun search(args: JsonObject): ConsolidationToolExecution {
        val query = args.stringArg("query")?.trim()?.takeIf { it.isNotEmpty() }
            ?: return error("query_required")
        val scope = args.scopeArg()
        val projectId = if (scope == null) null else projectIdForScope(scope)
        val limit = (args.intArg("limit") ?: 20).coerceIn(1, MemoryStore.MAX_SCOPE_PAGE)
        val entries = memory.searchInScope(projectId, query, limit)
        val (items, truncated) = itemsArray(entries)
        val payload = buildJsonObject {
            put("ok", true)
            put("scope", scope ?: MemoryStore.GLOBAL_SCOPE_NAME)
            put("items", items)
            put("returned", items.size)
            if (truncated) put("truncated", true)
        }.toString()
        return ConsolidationToolExecution(
            resultJson = capAgentToolResult(payload),
            effect = ConsolidationEffect(inspected = true),
        )
    }

    private suspend fun merge(args: JsonObject): ConsolidationToolExecution {
        val scope = args.scopeArg() ?: return error("scope_required")
        val keys = args.stringListArg("keys")?.takeIf { it.isNotEmpty() }
            ?: return error("keys_required")
        if (keys.size > MemoryStore.MAX_SCOPE_PAGE) return error("too_many_keys")
        val into = args.stringArg("into")?.trim()?.takeIf { it.isNotEmpty() }
            ?: return error("into_required")
        val value = args.stringArg("value")?.trim()?.takeIf { it.isNotEmpty() }
            ?: return error("value_required")
        val kind = args.stringArg("kind")?.trim()?.takeIf { it.isNotEmpty() }
        val importance = args.intArg("importance")
        val result = memory.mergeInScope(
            projectId = projectIdForScope(scope),
            keys = keys,
            into = into,
            value = value,
            kind = kind,
            importance = importance,
        )
        if (!result.success) return error(result.error ?: "merge_failed")
        val payload = buildJsonObject {
            put("ok", true)
            put("mergedKey", result.mergedKey)
            put("removedKeys", JsonArray(result.removedKeys.map { JsonPrimitive(it) }))
            put("sources", result.sources)
        }.toString()
        return ConsolidationToolExecution(
            resultJson = capAgentToolResult(payload),
            effect = ConsolidationEffect(
                mergeSucceeded = true,
                removedKeys = result.removedKeys.size,
            ),
        )
    }

    private suspend fun write(args: JsonObject): ConsolidationToolExecution {
        val scope = args.scopeArg() ?: return error("scope_required")
        val key = args.stringArg("key")?.trim()?.takeIf { it.isNotEmpty() }
            ?: return error("key_required")
        val value = args.stringArg("value")?.trim()?.takeIf { it.isNotEmpty() }
            ?: return error("value_required")
        val projectId = projectIdForScope(scope)
        val existing = memory.getInScope(projectId, key)
        val kind = args.stringArg("kind")?.trim()?.takeIf { it.isNotEmpty() }
            ?: existing?.kind
            ?: MemoryKinds.FACT
        val importance = args.intArg("importance") ?: existing?.importance ?: 3
        val result = memory.put(
            MemoryCandidate(
                key = key,
                value = value,
                kind = kind,
                importance = importance,
                confidence = 0.9,
                source = MemoryStore.SOURCE_MANUAL,
            ),
            projectId,
        )
        val entry = result.entry
        if (result.status != MemoryPutStatus.ACCEPTED || entry == null) {
            return error(result.reason.ifBlank { "write_rejected" })
        }
        val payload = buildJsonObject {
            put("ok", true)
            put("key", entry.key)
            put("kind", entry.kind)
            put("importance", entry.importance)
        }.toString()
        return ConsolidationToolExecution(
            resultJson = capAgentToolResult(payload),
            effect = ConsolidationEffect(writeSucceeded = true),
        )
    }

    private suspend fun forget(args: JsonObject): ConsolidationToolExecution {
        val scope = args.scopeArg() ?: return error("scope_required")
        val keys = args.stringListArg("keys")?.takeIf { it.isNotEmpty() }
            ?: return error("keys_required")
        val deleted = memory.forgetInScope(projectIdForScope(scope), keys)
        val payload = buildJsonObject {
            put("ok", true)
            put("deleted", JsonArray(deleted.map { JsonPrimitive(it) }))
            put("count", deleted.size)
        }.toString()
        return ConsolidationToolExecution(
            resultJson = capAgentToolResult(payload),
            effect = ConsolidationEffect(forgotten = deleted.size),
        )
    }

    private fun itemsArray(entries: List<MemoryEntry>): Pair<JsonArray, Boolean> {
        val items = ArrayList<JsonObject>()
        var estimate = 2
        var truncated = false
        for (entry in entries) {
            val item = buildJsonObject {
                put("key", entry.key)
                put("value", entry.value)
                put("kind", entry.kind)
                put("importance", entry.importance)
                put("updatedAt", entry.updatedAt)
            }
            val size = item.toString().length + 1
            if (estimate + size > MAX_LIST_JSON_CHARS) {
                truncated = true
                break
            }
            items += item
            estimate += size
        }
        return JsonArray(items) to truncated
    }

    private fun projectIdForScope(scope: String): String? =
        if (scope == MemoryStore.GLOBAL_SCOPE_NAME) null else scope

    private fun JsonObject.scopeArg(): String? =
        stringArg("scope")?.trim()?.takeIf { it.isNotEmpty() }

    private fun parseObject(raw: String): JsonObject? {
        val trimmed = raw.trim()
        if (trimmed.isEmpty()) return JsonObject(emptyMap())
        return runCatching { json.parseToJsonElement(trimmed) as? JsonObject }.getOrNull()
    }

    private fun JsonObject.stringArg(name: String): String? {
        val element = this[name] ?: return null
        if (element is JsonNull) return null
        val primitive = element as? JsonPrimitive ?: return null
        if (!primitive.isString) return null
        return primitive.content
    }

    private fun JsonObject.intArg(name: String): Int? {
        val element = this[name] ?: return null
        if (element is JsonNull) return null
        val primitive = element as? JsonPrimitive ?: return null
        if (primitive.isString) return primitive.content.toIntOrNull()
        return primitive.intOrNull
    }

    private fun JsonObject.stringListArg(name: String): List<String>? {
        val element = this[name] ?: return null
        if (element is JsonNull) return null
        val array = element as? JsonArray ?: return null
        val values = ArrayList<String>(array.size)
        for (item in array) {
            val primitive = item as? JsonPrimitive ?: return null
            if (!primitive.isString) return null
            values += primitive.content
        }
        return values
    }

    private fun error(code: String): ConsolidationToolExecution = ConsolidationToolExecution(
        buildJsonObject {
            put("ok", false)
            put("error", code)
        }.toString(),
    )

    companion object {
        private const val MAX_LIST_JSON_CHARS = 17_000
    }
}
