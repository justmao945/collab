package app.collab.model

/** Identity of the one currently paired Agent Node; origin is only a last-working address. */
data class NodeIdentity(val nodeId: String, val deviceId: String)

object RemoteNodeCachePolicy {
    fun identity(node: PairedNode): NodeIdentity =
        NodeIdentity(nodeId = node.nodeId.trim(), deviceId = node.deviceId)

    fun shouldClearOnPair(existing: PairedNode?, incoming: PairedNode): Boolean {
        if (existing == null) return false
        return existing.nodeId.isBlank() || identity(existing) != identity(incoming)
    }

    fun ownsCache(paired: PairedNode?, nodeId: String, deviceId: String): Boolean {
        if (paired == null || paired.nodeId.isBlank()) return false
        return paired.nodeId.trim() == nodeId.trim() && paired.deviceId == deviceId
    }

    fun <T> visible(paired: PairedNode?, cached: List<T>): List<T> =
        if (paired == null || paired.nodeId.isBlank()) emptyList() else cached
}
