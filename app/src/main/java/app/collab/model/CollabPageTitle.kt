package app.collab.model

/**
 * Returns a trimmed WebView page title, ignoring blank and placeholder titles.
 */
object CollabPageTitle {
    private val GENERIC_TITLES = setOf(
        "collab",
        "webview",
        "about:blank",
    )

    fun parse(raw: String?): String? {
        val title = raw?.trim()?.takeIf { it.isNotEmpty() } ?: return null
        if (title.lowercase() in GENERIC_TITLES) return null
        return title
    }
}
