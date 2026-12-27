package app.collab.net

import java.time.Instant
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.OffsetDateTime
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull

/** One normalized search hit before the provider-specific output shaping. */
internal data class RawWebResult(
    val title: String,
    val url: String,
    val snippet: String,
    val summary: String,
    val content: String,
    val siteName: String? = null,
    val date: String? = null,
)

internal const val WEB_SEARCH_DEFAULT_RESULTS = 5
internal const val WEB_SEARCH_MAX_RESULTS = 6

internal fun capText(text: String, limit: Int): String =
    if (text.length > limit) {
        text.take(limit) + "…[truncated ${text.length - limit} chars]"
    } else {
        text
    }

internal fun clampWebCount(count: Int?): Int =
    count?.coerceIn(1, WEB_SEARCH_MAX_RESULTS) ?: WEB_SEARCH_DEFAULT_RESULTS

internal fun shapeWebSearchResults(results: List<RawWebResult>, needContent: Boolean): String =
    buildJsonObject {
        put(
            "results",
            buildJsonArray {
                for (result in results.take(WEB_SEARCH_MAX_RESULTS)) {
                    add(
                        buildJsonObject {
                            put("title", capText(result.title, 160))
                            put("url", result.url)
                            put("snippet", capText(result.snippet, 180))
                            put("summary", capText(result.summary, 360))
                            result.siteName?.let { put("siteName", it) }
                            result.date?.let { put("date", it) }
                            if (needContent) put("content", capText(result.content, 800))
                        },
                    )
                }
            },
        )
    }.toString()

internal fun shapeWebPage(title: String, content: String): String =
    buildJsonObject {
        put("title", capText(title, 160))
        put("content", capText(content, 6000))
    }.toString()

internal fun normalizeHttpUrl(raw: String?): String? {
    val value = raw?.trim().orEmpty()
    if (value.isEmpty()) return null
    val url = value.toHttpUrlOrNull() ?: return null
    if (url.scheme != "http" && url.scheme != "https") return null
    return url.toString()
}

internal fun plainText(raw: String?): String {
    if (raw.isNullOrEmpty()) return ""
    val withoutTags = raw.replace(Regex("<[^>]*>"), " ")
    return decodeEntities(withoutTags)
        .replace(Regex("\\[([^\\]]+)\\]\\((https?://[^)\\s]+)\\)")) { match -> match.groupValues[1] }
        .replace(Regex("\\s+"), " ")
        .trim()
}

private val ISO_OUT: DateTimeFormatter =
    DateTimeFormatter.ofPattern("yyyy-MM-dd'T'HH:mm:ss.SSS'Z'").withZone(ZoneOffset.UTC)

private inline fun <T> tryParse(block: () -> T): T? = try {
    block()
} catch (_: Exception) {
    null
}

private fun parseDate(value: String): Instant? =
    tryParse { Instant.parse(value) }
        ?: tryParse { OffsetDateTime.parse(value).toInstant() }
        ?: tryParse {
            LocalDateTime.parse(value.replace(' ', 'T'), DateTimeFormatter.ISO_LOCAL_DATE_TIME)
                .toInstant(ZoneOffset.UTC)
        }
        ?: tryParse { LocalDate.parse(value).atStartOfDay(ZoneOffset.UTC).toInstant() }

internal fun normalizeDate(raw: String?): String? {
    val value = raw?.trim().orEmpty()
    if (value.isEmpty()) return null
    val instant = parseDate(value) ?: return value
    return ISO_OUT.format(instant)
}

internal fun toWebResult(
    title: String?,
    url: String?,
    text: String?,
    date: String?,
): RawWebResult? {
    val normalizedUrl = normalizeHttpUrl(url) ?: return null
    val cleanText = plainText(text)
    val cleanTitle = plainText(title).ifEmpty { normalizedUrl }
    return RawWebResult(
        title = cleanTitle,
        url = normalizedUrl,
        snippet = cleanText,
        summary = cleanText,
        content = cleanText,
        siteName = normalizedUrl.toHttpUrlOrNull()?.host?.removePrefix("www."),
        date = normalizeDate(date),
    )
}

private fun dedupKey(rawUrl: String): String {
    val url = rawUrl.toHttpUrlOrNull() ?: return rawUrl
    val host = url.host.lowercase().removePrefix("www.")
    var path = url.encodedPath
    if (path.length > 1 && path.endsWith("/")) path = path.dropLast(1)
    val query = if (url.query != null) "?${url.query}" else ""
    return "$host$path$query"
}

/** Merges engine result lists by URL consensus, then best rank, then first-seen order. */
internal fun mergeSearchResults(
    lists: List<List<RawWebResult>?>,
    limit: Int,
): List<RawWebResult> {
    class Merged(
        var result: RawWebResult,
        var engines: Int,
        var bestRank: Int,
        val order: Int,
    )

    val merged = LinkedHashMap<String, Merged>()
    for (list in lists) {
        if (list == null) continue
        for ((rank, result) in list.withIndex()) {
            val key = dedupKey(result.url)
            val existing = merged[key]
            if (existing == null) {
                merged[key] = Merged(result.copy(), 1, rank, merged.size)
                continue
            }
            existing.engines += 1
            if (rank < existing.bestRank) {
                existing.bestRank = rank
                existing.result = existing.result.copy(
                    title = result.title,
                    url = result.url,
                )
            }
            if (result.snippet.length > existing.result.snippet.length) {
                existing.result = existing.result.copy(snippet = result.snippet)
            }
            if (result.summary.length > existing.result.summary.length) {
                existing.result = existing.result.copy(summary = result.summary)
            }
            if (result.content.length > existing.result.content.length) {
                existing.result = existing.result.copy(content = result.content)
            }
            if (existing.result.date == null) {
                existing.result = existing.result.copy(date = result.date)
            }
            if (existing.result.siteName == null) {
                existing.result = existing.result.copy(siteName = result.siteName)
            }
        }
    }
    return merged.values
        .sortedWith(
            compareByDescending<Merged> { it.engines }
                .thenBy { it.bestRank }
                .thenBy { it.order },
        )
        .take(limit)
        .map { it.result }
}
