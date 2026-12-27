package app.collab.model

/** Identity of the one currently paired Agent Node that owns all remote Node cache rows. */
data class NodeIdentity(val origin: String, val deviceId: String)

/**
 * Pure cache-ownership rules:
 * - Switching to a different paired Node clears the previous Node's cached snapshots.
 * - The same Node (origin + deviceId, e.g. a nodeName edit) keeps its cache.
 * - Only the currently paired Node may write snapshot/event data into the cache.
 * - Unpaired state never exposes cached remote data.
 */
object RemoteNodeCachePolicy {
    fun identity(node: PairedNode): NodeIdentity =
        NodeIdentity(origin = node.origin.trim(), deviceId = node.deviceId)

    fun shouldClearOnPair(existing: PairedNode?, incoming: PairedNode): Boolean =
        existing != null && identity(existing) != identity(incoming)

    fun ownsCache(paired: PairedNode?, origin: String, deviceId: String): Boolean {
        if (paired == null) return false
        return paired.origin.trim() == origin.trim() && paired.deviceId == deviceId
    }

    fun <T> visible(paired: PairedNode?, cached: List<T>): List<T> =
        if (paired == null) emptyList() else cached
}
