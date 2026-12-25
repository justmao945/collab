package app.omp.collab.model

/**
 * Extracts the room title from the WebView page title format emitted by omp collab:
 * "<non-empty title> · omp collab".
 */
object CollabPageTitle {
    const val SUFFIX = " \u00B7 omp collab"

    private val GENERIC_TITLES = setOf(
        "omp collab",
        "collab",
        "omp",
        "webview",
        "about:blank",
    )

    fun parse(raw: String?): String? {
        if (raw == null) return null
        val trimmed = raw.trim()
        if (trimmed.length <= SUFFIX.length || !trimmed.endsWith(SUFFIX)) return null
        val base = trimmed.removeSuffix(SUFFIX).trim()
        if (base.isEmpty()) return null
        if (base.lowercase() in GENERIC_TITLES) return null
        return base
    }
}
