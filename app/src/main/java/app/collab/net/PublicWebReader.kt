package app.collab.net

import okhttp3.HttpUrl.Companion.toHttpUrlOrNull

/**
 * Small readability pass for the keyless public web reader: strips page chrome and turns the
 * main article into Markdown-ish text, mirroring craft's local Reader pipeline.
 */

private val NAMED_ENTITIES = mapOf(
    "amp" to "&",
    "lt" to "<",
    "gt" to ">",
    "quot" to "\"",
    "apos" to "'",
    "nbsp" to " ",
    "mdash" to "—",
    "ndash" to "–",
    "hellip" to "…",
    "copy" to "©",
    "reg" to "®",
    "middot" to "·",
    "laquo" to "«",
    "raquo" to "»",
    "ldquo" to "“",
    "rdquo" to "”",
    "lsquo" to "‘",
    "rsquo" to "’",
)

private val ENTITY_RE = Regex("&(#(?:[xX][0-9a-fA-F]+|\\d+)|[a-zA-Z][a-zA-Z0-9]+);")
private val TAG_RE = Regex("</?[^>]*>")
private val WHITESPACE_RE = Regex("\\s+")
private val CASE_DOT = setOf(RegexOption.IGNORE_CASE, RegexOption.DOT_MATCHES_ALL)

internal data class ReadablePage(val title: String, val content: String)

/** Decodes named and numeric HTML/XML entities. Unknown entities stay untouched. */
internal fun decodeEntities(text: String): String = ENTITY_RE.replace(text) { match ->
    val entity = match.groupValues[1]
    if (entity.startsWith("#")) {
        val hex = entity.length > 1 && (entity[1] == 'x' || entity[1] == 'X')
        val code = if (hex) {
            entity.substring(2).toIntOrNull(16)
        } else {
            entity.substring(1).toIntOrNull(10)
        }
        if (code == null || code <= 0 || code > 0x10FFFF) {
            match.value
        } else {
            runCatching { String(Character.toChars(code)) }.getOrDefault(match.value)
        }
    } else {
        NAMED_ENTITIES[entity.lowercase()] ?: match.value
    }
}

private fun stripTags(html: String): String = html.replace(TAG_RE, " ")

private fun collapseInline(text: String): String =
    text.replace(WHITESPACE_RE, " ").trim()

private fun visibleLength(html: String): Int =
    decodeEntities(stripTags(html)).filterNot { it.isWhitespace() }.length

/** Picks the longest article/main section when it has meaningful content, else the body. */
private fun pickMainHtml(html: String): String {
    for (tag in listOf("article", "main")) {
        var best = ""
        val pattern = Regex("<$tag\\b[^>]*>(.*?)</$tag>", CASE_DOT)
        for (match in pattern.findAll(html)) {
            val inner = match.groupValues[1]
            if (visibleLength(inner) > visibleLength(best)) best = inner
        }
        if (visibleLength(best) >= 200) return best
    }
    val body = Regex("<body\\b[^>]*>(.*?)</body>", CASE_DOT).find(html)
    return body?.groupValues?.get(1) ?: html
}

private fun removeElements(html: String, tags: List<String>): String {
    var out = html
    for (tag in tags) {
        out = Regex("<$tag\\b[^>]*>.*?</$tag>", CASE_DOT).replace(out, " ")
    }
    return out
}

private fun resolveHref(raw: String, baseUrl: String): String? {
    val href = decodeEntities(raw).trim()
    if (href.isEmpty() || href.startsWith("#")) return null
    val base = baseUrl.toHttpUrlOrNull() ?: return null
    val resolved = base.resolve(href) ?: return null
    if (resolved.scheme != "http" && resolved.scheme != "https") return null
    return resolved.toString()
}

private val LINK_RE = Regex(
    "<a\\b([^>]*?)\\bhref\\s*=\\s*(?:\"([^\"]*)\"|'([^']*)'|([^\\s>]+))([^>]*)>(.*?)</a>",
    CASE_DOT,
)

private fun renderLinks(html: String, baseUrl: String): String = LINK_RE.replace(html) { match ->
    val labelHtml = match.groups[6]?.value.orEmpty()
    val text = collapseInline(stripTags(labelHtml))
    if (text.isEmpty()) {
        ""
    } else {
        val rawHref = match.groups[2]?.value
            ?: match.groups[3]?.value
            ?: match.groups[4]?.value
            ?: ""
        val resolved = resolveHref(rawHref, baseUrl)
        if (resolved != null) "[$text]($resolved)" else text
    }
}

private const val BLOCK_TAGS =
    "p|div|section|article|main|header|footer|nav|aside|blockquote|figure|figcaption|ul|ol|dl|dt|dd|table|thead|tbody|tfoot|tr|form|fieldset|details|summary|address"

private fun renderBlocks(html: String): String {
    var out = html
    for (level in 1..6) {
        val pattern = Regex("<h$level\\b[^>]*>(.*?)</h$level>", CASE_DOT)
        out = pattern.replace(out) { match ->
            "\n\n${"#".repeat(level)} ${collapseInline(stripTags(match.groupValues[1]))}\n\n"
        }
    }
    out = Regex("<pre\\b[^>]*>(.*?)</pre>", CASE_DOT).replace(out) { match ->
        val code = decodeEntities(stripTags(match.groupValues[1]))
            .replace(Regex("\\r\\n?"), "\n")
            .trim()
        "\n\n```\n$code\n```\n\n"
    }
    out = out.replace(Regex("<li\\b[^>]*>", RegexOption.IGNORE_CASE), "\n- ")
    out = out.replace(Regex("<br\\s*/?>", RegexOption.IGNORE_CASE), "\n")
    out = out.replace(Regex("</t[dh]>", RegexOption.IGNORE_CASE), " | ")
    out = Regex("</(?:$BLOCK_TAGS)>", RegexOption.IGNORE_CASE).replace(out, "\n\n")
    out = Regex("<(?:$BLOCK_TAGS)\\b[^>]*>", RegexOption.IGNORE_CASE).replace(out, "\n\n")
    // Definition lists and nested markup are not worth preserving; remaining tags become spaces.
    return out.replace(Regex("</?[^>]+>"), " ")
}

private fun normalizeText(text: String): String =
    text.replace(Regex("\\r\\n?"), "\n")
        .split('\n')
        .joinToString("\n") { line ->
            line.replace(Regex("[ \\t\\f\\v\\u00a0]+"), " ").trim()
        }
        .replace(Regex("\\n{3,}"), "\n\n")
        .trim()

/** Extracts the page title and readable Markdown-ish text, capped to a reader-sized result. */
internal fun extractReadableHtml(html: String, baseUrl: String): ReadablePage {
    val titleMatch = Regex("<title\\b[^>]*>(.*?)</title>", CASE_DOT).find(html)
    var title = titleMatch
        ?.let { collapseInline(decodeEntities(stripTags(it.groupValues[1]))) }
        .orEmpty()
    val main = pickMainHtml(html.take(2_000_000))
    var body = main
        .replace(Regex("<!--.*?-->", RegexOption.DOT_MATCHES_ALL), " ")
        .replace(Regex("<!\\[CDATA\\[.*?\\]\\]>", RegexOption.DOT_MATCHES_ALL), " ")
    body = removeElements(
        body,
        listOf(
            "script", "style", "noscript", "template", "svg", "canvas", "iframe", "object",
            "embed", "select", "option", "textarea", "button", "nav", "footer", "aside", "form",
        ),
    )
    body = renderLinks(body, baseUrl)
        .replace(Regex("<img\\b[^>]*>", RegexOption.IGNORE_CASE), " ")
    body = renderBlocks(body)
    val content = normalizeText(decodeEntities(body))
    if (title.isEmpty()) {
        title = Regex("(?:^|\\n)#{1,3}\\s+(.+)").find(content)?.groupValues?.get(1)?.trim().orEmpty()
    }
    val limit = 20_000
    val shaped = if (content.length > limit) {
        content.take(limit) + "…[truncated ${content.length - limit} chars]"
    } else {
        content
    }
    return ReadablePage(title.take(300), shaped)
}
