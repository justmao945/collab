package app.omp.collab.model

import java.net.IDN
import java.net.URI
import java.net.URISyntaxException

/**
 * Validation for omp collab deep links.
 *
 * The original raw string is never trimmed, decoded, or normalized. [isValid] only inspects it:
 * callers must persist the exact [raw] value they received.
 */
object CollabDeepLink {
    private const val HTTPS_PREFIX = "https://"

    fun isValid(raw: String): Boolean {
        if (raw.isEmpty() || !raw.startsWith(HTTPS_PREFIX, ignoreCase = true)) return false
        // Reject controls, whitespace, and backslashes to avoid parser differentials.
        if (raw.any { it.isWhitespace() || Character.isISOControl(it) || it == '\\' }) return false

        val afterScheme = raw.substring(HTTPS_PREFIX.length)
        val authorityEnd = afterScheme.indexOfFirst { it == '/' || it == '?' || it == '#' }
        val authority = if (authorityEnd < 0) afterScheme else afterScheme.substring(0, authorityEnd)
        if (authority.isEmpty()) return false
        // Userinfo is never accepted for a collab deep link.
        if (authority.contains('@')) return false
        if (!isValidAuthority(authority)) return false

        // A fragment is required and must contain at least one character. Everything after the
        // first '#' is the raw fragment (it may itself contain more '#' characters).
        val fragmentStart = raw.indexOf('#')
        return fragmentStart >= 0 && fragmentStart + 1 < raw.length
    }

    private fun isValidAuthority(authority: String): Boolean {
        if (authority.startsWith("[")) {
            val closing = authority.indexOf(']')
            if (closing <= 1) return false
            val literal = authority.substring(1, closing)
            if (!isValidIpv6Literal(literal)) return false
            val remainder = authority.substring(closing + 1)
            if (remainder.isEmpty()) return true
            if (!remainder.startsWith(':')) return false
            return isValidPort(remainder.substring(1))
        }

        val colon = authority.indexOf(':')
        val host: String
        if (colon >= 0) {
            if (authority.indexOf(':', colon + 1) >= 0) return false
            host = authority.substring(0, colon)
            if (!isValidPort(authority.substring(colon + 1))) return false
        } else {
            host = authority
        }
        return isValidRegName(host)
    }

    private fun isValidIpv6Literal(literal: String): Boolean {
        if (literal.isEmpty() || !literal.contains(':')) return false
        return try {
            URI("https://[$literal]").host != null
        } catch (_: URISyntaxException) {
            false
        }
    }

    private fun isValidRegName(host: String): Boolean {
        if (host.isEmpty() || host.length > 253) return false
        if (host.any { it == '%' || it == '@' || it == ':' || it == '[' || it == ']' ||
                it == '/' || it == '?' || it == '#' || it == '\\' }
        ) {
            return false
        }
        val withoutTrailingDot = if (host.endsWith('.')) host.dropLast(1) else host
        if (withoutTrailingDot.isEmpty()) return false
        val ascii = try {
            IDN.toASCII(withoutTrailingDot, IDN.USE_STD3_ASCII_RULES)
        } catch (_: IllegalArgumentException) {
            return false
        }
        if (ascii.isEmpty() || ascii.length > 253) return false
        val labels = ascii.split('.')
        for (label in labels) {
            if (label.isEmpty() || label.length > 63) return false
            if (label.startsWith('-') || label.endsWith('-')) return false
            if (label.any { !(it in 'a'..'z' || it in 'A'..'Z' || it in '0'..'9' || it == '-') }) {
                return false
            }
        }
        if (labels.all { label -> label.all { it in '0'..'9' } }) {
            return isValidIpv4(labels)
        }
        return true
    }

    private fun isValidIpv4(labels: List<String>): Boolean {
        if (labels.size != 4) return false
        return labels.all { label ->
            if (label.length > 1 && label.startsWith('0')) return@all false
            val value = label.toIntOrNull() ?: return@all false
            value in 0..255
        }
    }

    private fun isValidPort(port: String): Boolean {
        if (port.isEmpty() || port.length > 5) return false
        if (port.any { it !in '0'..'9' }) return false
        val value = port.toIntOrNull() ?: return false
        return value in 1..65535
    }
}
