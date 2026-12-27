package app.collab.net

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

/** Pure parsers for the three keyless public search engines. */

private val JsonLoose = Json {
    ignoreUnknownKeys = true
    isLenient = true
}

private fun JsonObject.stringField(name: String): String? {
    val primitive = this[name] as? JsonPrimitive ?: return null
    return if (primitive.isString) primitive.content else null
}

private fun JsonObject.stringListField(name: String): List<String> {
    val array = this[name] as? JsonArray ?: return emptyList()
    return array.mapNotNull { element ->
        (element as? JsonPrimitive)?.takeIf { it.isString }?.content
    }
}

private fun parseJsonText(text: String): JsonElement? =
    runCatching { JsonLoose.parseToJsonElement(text) }.getOrNull()

/** Parallel's public MCP web_search tool: objective plus query, no credentials. */
internal fun parseParallelMcpOutput(output: McpToolOutput): List<RawWebResult> {
    output.structuredContent?.let { structured ->
        val parsed = parseParallelPayload(structured)
        if (parsed.isNotEmpty()) return parsed
    }
    for (text in output.texts) {
        val element = parseJsonText(text) ?: continue
        val parsed = parseParallelPayload(element)
        if (parsed.isNotEmpty()) return parsed
    }
    return emptyList()
}

private fun parseParallelPayload(payload: JsonElement): List<RawWebResult> {
    val root = payload as? JsonObject ?: return emptyList()
    val results = root["results"] as? JsonArray ?: return emptyList()
    val out = mutableListOf<RawWebResult>()
    for (entry in results) {
        val row = entry as? JsonObject ?: continue
        val excerpts = row.stringListField("excerpts").filter { it.trim().isNotEmpty() }
        val result = toWebResult(
            title = row.stringField("title"),
            url = row.stringField("url"),
            text = excerpts.joinToString("\n\n"),
            date = row.stringField("publish_date") ?: row.stringField("published_date"),
        )
        if (result != null) out += result
    }
    return out
}

/** Exa's public MCP web_search_exa tool: structured results or text sections. */
internal fun parseExaMcpOutput(output: McpToolOutput): List<RawWebResult> {
    output.structuredContent?.let { structured ->
        val parsed = parseExaJsonResults(structured)
        if (parsed.isNotEmpty()) return parsed
    }
    if (output.texts.isEmpty()) return emptyList()
    return parseExaText(output.texts.joinToString("\n\n"))
}

private fun exaField(section: String, label: String): String? {
    val regex = Regex("(?:^|\\n)${Regex.escape(label)}:\\s*([^\\n]*)")
    val value = regex.find(section)?.groupValues?.get(1)?.trim()
    return value?.takeIf { it.isNotEmpty() && it != "N/A" }
}

private fun exaTextBody(section: String): String {
    val regex = Regex("(?:^|\\n)(?:Highlights|Text):\\s*([\\s\\S]*)$")
    val value = regex.find(section)?.groupValues?.get(1)?.trim()
    return value?.takeIf { it.isNotEmpty() && it != "N/A" }.orEmpty()
}

private val EXA_SECTION_SPLIT = Regex(
    "\\n{2,}(?:---\\n{2,})?(?=Title:[^\\n]*\\n(?:URL|Published|Published Date|Author|Text|Highlights):)",
)

private fun parseExaText(raw: String): List<RawWebResult> {
    val out = mutableListOf<RawWebResult>()
    val text = raw.replace(Regex("\\r\\n?"), "\n").trim()
    if (text.isEmpty()) return out
    for (chunk in EXA_SECTION_SPLIT.split(text)) {
        val section = chunk.trim()
        if (!section.startsWith("Title:")) continue
        val result = toWebResult(
            title = exaField(section, "Title"),
            url = exaField(section, "URL"),
            text = exaTextBody(section),
            date = exaField(section, "Published") ?: exaField(section, "Published Date"),
        )
        if (result != null) out += result
    }
    return out
}

private fun parseExaJsonResults(payload: JsonElement): List<RawWebResult> {
    val root = payload as? JsonObject ?: return emptyList()
    val results = root["results"] as? JsonArray ?: return emptyList()
    val out = mutableListOf<RawWebResult>()
    for (entry in results) {
        val row = entry as? JsonObject ?: continue
        val highlights = row.stringListField("highlights").joinToString("\n")
        val text = listOf(
            highlights,
            row.stringField("summary").orEmpty(),
            row.stringField("text").orEmpty(),
        ).firstOrNull { it.trim().isNotEmpty() }.orEmpty()
        val result = toWebResult(
            title = row.stringField("title"),
            url = row.stringField("url"),
            text = text,
            date = row.stringField("publishedDate") ?: row.stringField("published_date"),
        )
        if (result != null) out += result
    }
    return out
}

/** Keenable's public JSON endpoint: no account, rate limited per IP; best-effort fallback only. */
internal fun parseKeenableSearch(payload: JsonElement?): List<RawWebResult> {
    val root = payload as? JsonObject ?: return emptyList()
    val results = root["results"] as? JsonArray ?: return emptyList()
    val out = mutableListOf<RawWebResult>()
    for (entry in results) {
        val row = entry as? JsonObject ?: continue
        val snippet = row.stringField("snippet")?.takeIf { it.isNotEmpty() }
            ?: row.stringField("description")
        val result = toWebResult(
            title = row.stringField("title"),
            url = row.stringField("url"),
            text = snippet,
            date = row.stringField("published_at") ?: row.stringField("acquired_at"),
        )
        if (result != null) out += result
    }
    return out
}
