package app.collab.model

import java.util.Base64
import app.collab.net.NodeJson
import java.nio.charset.StandardCharsets
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString

const val RESOURCE_KIND_IMAGE = "image"
const val RESOURCE_KIND_WEB = "web"
const val RESOURCE_KIND_PDF = "pdf"
const val RESOURCE_KIND_VIDEO = "video"
const val RESOURCE_KIND_TEXT = "text"
const val RESOURCE_KIND_OTHER = "other"

const val DEFAULT_RESOURCE_CACHE_MB = 512
val RESOURCE_CACHE_OPTIONS_MB: List<Int> = listOf(256, 512, 1024)
const val RESOURCE_CONTENT_CHUNK_BYTES = 1024 * 1024

@Serializable
data class ResourceItem(
    val id: String = "",
    val workerId: String = "",
    val workerTitle: String = "",
    val projectId: String = "",
    val projectName: String = "",
    val nodeId: String = "",
    val name: String = "",
    val relPath: String = "",
    val kind: String = RESOURCE_KIND_OTHER,
    val mime: String = "",
    val sizeBytes: Long = 0,
    val sha256: String = "",
    @Serializable(with = Rfc3339TimestampSerializer::class)
    val modifiedAt: Long = 0,
    val origin: String = "deliverable",
) {
    val isImage: Boolean get() = kind == RESOURCE_KIND_IMAGE
    val isWeb: Boolean get() = kind == RESOURCE_KIND_WEB
}

@Serializable
data class ResourcePage(
    val resources: List<ResourceItem> = emptyList(),
    val nextCursor: String = "",
)

@Serializable
data class ResourceContent(
    val id: String = "",
    val name: String = "",
    val mime: String = "",
    val offset: Long = 0,
    val nextOffset: Long = 0,
    val eof: Boolean = false,
    val totalSize: Long = 0,
    val sha256: String = "",
    val dataBase64: String = "",
)

@Serializable
data class ResourceListRequest(
    val projectId: String? = null,
    val workerId: String? = null,
    val cursor: String? = null,
    val limit: Int = 200,
)

fun encodeResourceToken(item: ResourceItem): String = Base64.getUrlEncoder().withoutPadding().encodeToString(
    NodeJson.encodeToString(ResourceItem.serializer(), item).toByteArray(StandardCharsets.UTF_8),
)

fun decodeResourceToken(token: String): ResourceItem? = runCatching {
    val bytes = Base64.getUrlDecoder().decode(token)
    NodeJson.decodeFromString(ResourceItem.serializer(), String(bytes, StandardCharsets.UTF_8))
        .takeIf { it.id.isNotBlank() }
}.getOrNull()

/** WebView virtual origin used for local HTML previews; subresources resolve below it. */
fun formatResourceBytes(bytes: Long): String = when {
    bytes < 0L -> "0 B"
    bytes < 1024L -> "$bytes B"
    bytes < 1024L * 1024L -> String.format(java.util.Locale.ROOT, "%.1f KB", bytes / 1024.0)
    bytes < 1024L * 1024L * 1024L -> String.format(java.util.Locale.ROOT, "%.1f MB", bytes / (1024.0 * 1024.0))
    else -> String.format(java.util.Locale.ROOT, "%.2f GB", bytes / (1024.0 * 1024.0 * 1024.0))
}

const val RESOURCE_WEB_ORIGIN = "https://collab-artifact.local"
const val RESOURCE_WEB_BASE_URL = "$RESOURCE_WEB_ORIGIN/"

/**
 * Maps an intercepted virtual-origin URL path ("/style.css", "/assets/app.js") to a clean relative
 * path below the main HTML file's directory. Returns null when the path escapes or is malformed.
 */
fun webSubresourcePathFor(urlPath: String?): String? {
    if (urlPath.isNullOrBlank()) return null
    val cleanUrl = urlPath.substringBefore('?').substringBefore('#').let { raw ->
        runCatching { java.net.URLDecoder.decode(raw, StandardCharsets.UTF_8.toString()) }.getOrDefault(raw)
    }
    if (cleanUrl.contains('\\') || cleanUrl.contains('\u0000')) return null
    val parts = cleanUrl.trimStart('/').split('/').filter { it.isNotEmpty() && it != "." }
    val stack = ArrayList<String>(parts.size)
    for (part in parts) {
        if (part == "..") return null
        stack.add(part)
    }
    return stack.joinToString("/").takeIf { it.isNotBlank() }
}
