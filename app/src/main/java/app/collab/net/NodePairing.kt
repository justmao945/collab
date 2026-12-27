package app.collab.net

import app.collab.data.PairingStore
import app.collab.model.PairedNode
import kotlinx.coroutines.CancellationException

/**
 * Pairing/rescan state machine:
 * - Unknown or different nodeId: POST /v1/pair, store new identity; NodeCacheStore clears remote caches.
 * - Same nodeId: verify the scanned origin with the existing device token via authenticated GET /v1/node.
 *   Success updates origin/nodeName without consuming the fresh QR code or rotating credentials.
 *   401/403 falls through to POST /v1/pair with the fresh code; transport/404/5xx/mismatch never
 *   overwrite the existing working origin or token.
 */
class NodePairing(
    private val gateway: NodeGateway,
    private val store: PairingStore,
    private val deviceName: () -> String,
    private val clock: () -> Long = System::currentTimeMillis,
) {
    suspend fun pair(rawQr: String): PairedNode {
        val qr = QrPayloadParser.parse(rawQr)
        val existing = store.getPaired()
        if (existing != null && existing.nodeId == qr.nodeId) {
            val existingConnection = NodeConnection(
                nodeId = existing.nodeId,
                origin = qr.origin,
                nodeName = existing.nodeName,
                deviceId = existing.deviceId,
                token = existing.token,
            )
            try {
                val info = gateway.getNode(existingConnection)
                if (info.nodeId != qr.nodeId) {
                    throw NodeException(
                        0,
                        "node_identity_mismatch",
                        "Agent Node identity does not match the paired node.",
                    )
                }
                val updated = existing.copy(
                    origin = qr.origin,
                    nodeName = info.nodeName.ifBlank { existing.nodeName },
                )
                store.savePaired(updated)
                return updated
            } catch (e: CancellationException) {
                throw e
            } catch (e: NodeException) {
                if (e.status != 401 && e.status != 403) throw e
                // Expired/revoked device token at a valid origin: fall through and pair fresh code.
            } catch (e: NodeTransportException) {
                throw e
            }
        }
        val connection = gateway.pair(qr, deviceName().trim().ifEmpty { "Android" })
        if (connection.nodeId != qr.nodeId) {
            throw NodeException(
                0,
                "node_identity_mismatch",
                "Pairing response nodeId does not match the QR.",
            )
        }
        val paired = PairedNode(
            nodeId = connection.nodeId,
            origin = connection.origin,
            nodeName = connection.nodeName,
            deviceId = connection.deviceId,
            token = connection.token,
            pairedAt = clock(),
        )
        store.savePaired(paired)
        return paired
    }

    suspend fun unpair() {
        store.clearPaired()
    }
}
