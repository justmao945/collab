package app.collab.resource

import app.collab.data.NodeCacheStore
import app.collab.director.MissingPairingException
import app.collab.model.NodeConnection
import app.collab.model.RemoteNodeCachePolicy
import app.collab.model.toConnection
import app.collab.net.NodeGateway
import app.collab.net.NodeRouter

/** LAN-first, relay-fallback per-node routing with pairing-ownership checks before and after each call. */
fun resourceTransport(
    cache: NodeCacheStore,
    router: NodeRouter,
    gateway: NodeGateway,
): ResourceTransport = object : ResourceTransport {
    override suspend fun <T> onNode(nodeId: String, call: suspend (NodeConnection) -> T): T {
        val paired = cache.getPaired(nodeId) ?: throw MissingPairingException()
        if (paired.endpoints.isEmpty()) throw MissingPairingException()
        return router.run(paired.nodeId, paired.endpoints) { endpoint ->
            val connection = paired.toConnection(endpoint)
            gateway.connect(connection)
            val current = cache.getPaired(nodeId)
            if (!RemoteNodeCachePolicy.ownsCache(current, connection.nodeId, connection.deviceId)) {
                throw MissingPairingException()
            }
            val result = call(connection)
            val after = cache.getPaired(nodeId)
            if (!RemoteNodeCachePolicy.ownsCache(after, connection.nodeId, connection.deviceId)) {
                throw MissingPairingException()
            }
            result
        }
    }
}
