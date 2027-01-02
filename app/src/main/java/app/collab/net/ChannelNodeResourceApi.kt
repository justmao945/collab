package app.collab.net

import app.collab.model.NodeConnection
import app.collab.model.ResourceContent
import app.collab.model.ResourceListRequest
import app.collab.model.ResourcePage
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

internal suspend fun channelNodeResourceList(
    connection: NodeConnection,
    request: ResourceListRequest,
    postJson: suspend (NodeConnection, String, ByteArray) -> JsonElement,
): ResourcePage {
    val body = NodeJson.encodeToString(ResourceListRequest.serializer(), request).toByteArray(Charsets.UTF_8)
    val path = ChannelNodeCodec.buildPath(listOf("v1", "resources", "list"))
    val element = postJson(connection, path, body)
    return ChannelNodeCodec.decode(ResourcePage.serializer(), ChannelNodeCodec.requireObject(element, "resources"))
}

internal suspend fun channelNodeResourceContent(
    connection: NodeConnection,
    id: String,
    pathParam: String?,
    offset: Long,
    length: Int,
    postJson: suspend (NodeConnection, String, ByteArray) -> JsonElement,
): ResourceContent {
    val payload = buildJsonObject {
        put("id", id)
        if (pathParam != null) put("path", pathParam)
        put("offset", offset)
        put("length", length)
    }.toString().toByteArray(Charsets.UTF_8)
    val path = ChannelNodeCodec.buildPath(listOf("v1", "resources", "content"))
    val element = postJson(connection, path, payload)
    return ChannelNodeCodec.decode(
        ResourceContent.serializer(),
        ChannelNodeCodec.requireObject(element, "resource content"),
    )
}
