package app.collab.net

import okhttp3.HttpUrl.Companion.toHttpUrlOrNull

private val IPV4_RE = Regex("^(\\d{1,3})\\.(\\d{1,3})\\.(\\d{1,3})\\.(\\d{1,3})$")

/** True for localhost, loopback, RFC1918, CGNAT, link-local and IPv6 ULA/link-local hosts. */
private fun isPrivateHost(hostname: String): Boolean {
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
