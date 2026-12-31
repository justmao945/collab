package app.collab.model

import kotlinx.serialization.Serializable

/** One reachable Agent Node channel endpoint. URLs never carry a path. */
@Serializable
data class NodeEndpoint(
    val type: String,
    val url: String,
) {
    val isLan: Boolean get() = type == TYPE_LAN
    val isRelay: Boolean get() = type == TYPE_RELAY

    companion object {
        const val TYPE_LAN = "lan"
        const val TYPE_RELAY = "relay"
    }
}

@Serializable
data class PairedNode(
    val nodeId: String,
    val nodeName: String,
    /** Base64-standard 32-byte node channel key from the pairing QR. */
    val key: String,
    val endpoints: List<NodeEndpoint>,
    val deviceId: String,
    val token: String,
    val pairedAt: Long,
)

/** One resolved pairing identity plus the specific endpoint chosen for a request. */
data class NodeConnection(
    val nodeId: String,
    val nodeName: String,
    val deviceId: String,
    val token: String,
    val key: String,
    val endpoint: NodeEndpoint,
)

fun PairedNode.toConnection(endpoint: NodeEndpoint): NodeConnection = NodeConnection(
    nodeId = nodeId,
    nodeName = nodeName,
    deviceId = deviceId,
    token = token,
    key = key,
    endpoint = endpoint,
)

/** Stable LAN-before-relay order without dropping duplicate endpoint types. */
fun prioritizeEndpoints(endpoints: List<NodeEndpoint>): List<NodeEndpoint> =
    endpoints.filter { it.isLan } + endpoints.filterNot { it.isLan }

/** UI-facing agent row carrying its owning node label; wire DTO stays unchanged. */
data class NodeAgentItem(
    val nodeId: String,
    val nodeName: String,
    val agent: NodeAgent,
) {
    val id: String get() = agent.id
    val name: String get() = agent.name
    val description: String get() = agent.description
    val provider: String get() = agent.provider
    val modelAlias: String get() = agent.modelAlias
    val modelName: String get() = agent.modelName
    val modelId: String get() = agent.modelId
    val effort: String get() = agent.effort
    val revision: Int get() = agent.revision
    val tier: String get() = agent.tier
    val executor: String get() = agent.executor
    val role: String get() = agent.role
    val configured: Boolean get() = agent.configured
}

/** UI-facing project row carrying its owning node label. */
data class NodeProjectItem(
    val nodeId: String,
    val nodeName: String,
    val project: ProjectInfo,
) {
    val id: String get() = project.id
    val name: String get() = project.name
    val root: String get() = project.root
    val activeWorkers: Int get() = project.activeWorkers
}

/** Short display form of a node id for compact rows and picker labels. */
fun shortNodeId(nodeId: String): String {
    val trimmed = nodeId.trim()
    return if (trimmed.length <= 8) trimmed else trimmed.take(8)
}
