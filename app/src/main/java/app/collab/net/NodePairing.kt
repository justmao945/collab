package app.collab.net

import app.collab.data.PairingStore
import app.collab.model.NodeConnection
import app.collab.model.NodeEndpoint
import app.collab.model.PairedNode
import app.collab.model.prioritizeEndpoints
import app.collab.model.toConnection
import kotlinx.coroutines.CancellationException

/**
 * Pairing/rescan state machine for sealed-channel QR v2:
 * - Unknown nodeId: POST /v1/pair over the scanned endpoints (router tries LAN then relay).
 * - Known nodeId: verify the existing device token via GET /v1/node over the scanned endpoints;
 *   success merges endpoints (LAN before relay), updates the name and keeps key/token/deviceId.
 *   401/channel_auth falls through to fresh pairing with the scanned key/code.
 *   Transport/other errors leave the existing pairing unchanged.
 */
class NodePairing(
    private val gateway: NodeGateway,
    private val store: PairingStore,
    private val deviceName: () -> String,
    private val clock: () -> Long = System::currentTimeMillis,
    private val router: NodeRouter = NodeRouter(),
) {
    suspend fun pair(rawQr: String): PairedNode {
        val qr = QrPayloadParser.parse(rawQr)
        val existing = store.getPaired(qr.nodeId)
        if (existing != null) {
            try {
                val info = router.run(qr.nodeId, qr.endpoints) { endpoint ->
                    val connection = existing.toConnection(endpoint)
                    gateway.connect(connection)
                    gateway.getNode(connection)
                }
                if (info.nodeId != qr.nodeId) {
                    throw NodeException(
                        0,
                        "node_identity_mismatch",
                        "Agent Node identity does not match the paired node.",
                    )
                }
                val updated = existing.copy(
                    nodeName = info.nodeName.ifBlank {
                        existing.nodeName.ifBlank { qr.name }
                    },
                    endpoints = mergeEndpoints(existing.endpoints, qr.endpoints),
                )
                store.savePaired(updated)
                return updated
            } catch (e: CancellationException) {
                throw e
            } catch (e: NodeException) {
                if (e.status != 401 && e.code != "channel_auth") throw e
                // Expired/revoked token or rotated key: fall through to fresh pairing.
            }
        }
        val connection = router.run(qr.nodeId, qr.endpoints) { endpoint ->
            gateway.connect(
                NodeConnection(
                    nodeId = qr.nodeId,
                    nodeName = qr.name,
                    deviceId = "",
                    token = "",
                    key = qr.key,
                    endpoint = endpoint,
                ),
            )
            gateway.pair(qr, endpoint, deviceName().trim().ifEmpty { "Android" })
        }
        if (connection.nodeId != qr.nodeId) {
            throw NodeException(
                0,
                "node_identity_mismatch",
                "Pairing response nodeId does not match the QR.",
            )
        }
        val paired = PairedNode(
            nodeId = connection.nodeId,
            nodeName = connection.nodeName.ifBlank { qr.name },
            key = connection.key.ifBlank { qr.key },
            endpoints = qr.endpoints,
            deviceId = connection.deviceId,
            token = connection.token,
            pairedAt = clock(),
        )
        store.savePaired(paired)
        gateway.closeNode(paired.nodeId)
        return paired
    }

    /** Local-only removal of one node's credentials and device token. */
    suspend fun unpair(nodeId: String) {
        store.removePaired(nodeId)
        gateway.closeNode(nodeId)
    }

    suspend fun unpairAll() {
        val nodes = store.listPaired()
        for (node in nodes) unpair(node.nodeId)
    }

    companion object {
        /** Union of endpoints, deduplicated by type+url, ordered LAN before relay. */
        fun mergeEndpoints(
            existing: List<NodeEndpoint>,
            scanned: List<NodeEndpoint>,
        ): List<NodeEndpoint> {
            val seen = HashSet<Pair<String, String>>()
            val merged = ArrayList<NodeEndpoint>()
            for (endpoint in existing + scanned) {
                if (seen.add(endpoint.type to endpoint.url)) merged += endpoint
            }
            return prioritizeEndpoints(merged)
        }
    }
}
