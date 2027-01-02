package app.collab

import app.collab.model.ResourceItem
import app.collab.model.decodeResourceToken
import app.collab.model.encodeResourceToken
import java.net.URLEncoder
import java.nio.charset.StandardCharsets

data class Resources(val workerId: String? = null, val nodeId: String? = null) : AppRoute
data object ResourceCacheSettings : AppRoute

sealed interface ResourcePreviewRoute : AppRoute {
    val item: ResourceItem
    val kindTag: String
}

data class ResourceImageViewer(override val item: ResourceItem) : ResourcePreviewRoute {
    override val kindTag: String get() = "image"
}

data class ResourceWebPreview(override val item: ResourceItem) : ResourcePreviewRoute {
    override val kindTag: String get() = "web"
}

data class ResourceTextPreview(override val item: ResourceItem) : ResourcePreviewRoute {
    override val kindTag: String get() = "text"
}

internal fun encodeResourcesRoute(route: Resources): String {
    val worker = route.workerId ?: return "resources"
    val node = route.nodeId.orEmpty()
    return "resources:w:" + urlEncode(node) + ":" + urlEncode(worker)
}

internal fun encodeResourcePreviewRoute(route: ResourcePreviewRoute): String =
    "resource-${route.kindTag}:" + encodeResourceToken(route.item)

internal fun decodeResourcesRoute(raw: String): AppRoute {
    if (raw == "resources") return Resources()
    val rest = raw.removePrefix("resources:w:")
    val split = rest.indexOf(':')
    if (split < 0) return Resources()
    val node = urlDecode(rest.substring(0, split)).ifBlank { null }
    val worker = urlDecode(rest.substring(split + 1))
    return if (worker.isBlank()) Resources() else Resources(worker, node)
}

internal fun decodeResourcePreviewRoute(raw: String): AppRoute {
    val colon = raw.indexOf(':')
    if (colon <= 0) return AppRoute.Tasks
    val item = decodeResourceToken(raw.substring(colon + 1)) ?: return AppRoute.Tasks
    return when (raw.substring(0, colon)) {
        "resource-image" -> ResourceImageViewer(item)
        "resource-web" -> ResourceWebPreview(item)
        "resource-text" -> ResourceTextPreview(item)
        else -> AppRoute.Tasks
    }
}

private fun urlEncode(value: String): String =
    URLEncoder.encode(value, StandardCharsets.UTF_8.toString()).replace("+", "%20")

private fun urlDecode(value: String): String =
    java.net.URLDecoder.decode(value, StandardCharsets.UTF_8.toString())
