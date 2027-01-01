package app.collab

import android.annotation.SuppressLint
import android.os.Build
import app.collab.data.ChatStore
import app.collab.data.NodeCacheStore
import app.collab.data.SettingsStore
import app.collab.data.WorkerSummaryStore
import app.collab.data.trackWorkerMutation
import app.collab.model.NodeAgentDetail
import app.collab.model.NodeConnection
import app.collab.model.NodeProvider
import app.collab.model.PairedNode
import app.collab.model.RemoteNodeCachePolicy
import app.collab.model.WorkerSummary
import app.collab.model.toConnection
import app.collab.net.MultiNodeSyncController
import app.collab.net.NodeGateway
import app.collab.net.NodePairing
import app.collab.net.NodeRouter
import app.collab.net.QrFormatException
import java.util.UUID

/** App-level multi-node session operations: pairing, local unpair and worker mutations. */
class AppNodeSession(
    private val gateway: NodeGateway,
    private val cache: NodeCacheStore,
    private val workers: WorkerSummaryStore,
    private val chat: ChatStore,
    private val settings: SettingsStore,
    private val sync: MultiNodeSyncController,
    private val clock: () -> Long,
    private val router: NodeRouter = NodeRouter(),
) {
    private val pairing = NodePairing(gateway, cache, ::deviceName, clock, router)

    suspend fun pair(rawQr: String): PairedNode {
        val paired = try {
            pairing.pair(rawQr)
        } catch (e: QrFormatException) {
            throw ClientError("invalid_qr", e.message ?: "Invalid pairing QR code.")
        }
        settings.clearPairingResetNotice()
        return paired
    }

    /** Local-only unpair of every paired node; local chat is preserved. */
    suspend fun unpair() {
        pairing.unpairAll()
        workers.clear()
        sync.watchWorker(null)
        settings.clearPairingResetNotice()
    }

    /** Local-only unpair of one node; local chat and other pairings are preserved. */
    suspend fun unpair(nodeId: String) {
        pairing.unpair(nodeId)
        workers.clearNode(nodeId)
        settings.clearPairingResetNotice()
    }

    suspend fun syncNow(): Result<Unit> = sync.refreshNow()

    suspend fun getAgent(agentId: String, nodeId: String? = null): NodeAgentDetail {
        val paired = resolvePaired(nodeId)
        return router.run(paired.nodeId, paired.endpoints) { endpoint ->
            val connection = paired.toConnection(endpoint)
            gateway.connect(connection)
            gateway.getAgent(connection, agentId)
        }
    }

    /** Provider key configuration reported by the Node (never the phone-local key state). */
    suspend fun getProviders(nodeId: String? = null): List<NodeProvider> {
        val paired = resolvePaired(nodeId)
        return router.run(paired.nodeId, paired.endpoints) { endpoint ->
            val connection = paired.toConnection(endpoint)
            gateway.connect(connection)
            gateway.getProviders(connection)
        }
    }

    suspend fun steerWorker(
        workerId: String,
        message: String,
        intentKey: String?,
        nodeId: String? = null,
    ): WorkerSummary {
        val clean = message.trim()
        if (clean.isEmpty() || clean.length > MAX_MESSAGE_CHARS) {
            throw ClientError("invalid_input", "Steer message must be 1..8000 characters.")
        }
        val paired = pairedForWorker(workerId, nodeId)
        val key = if (intentKey != null) {
            "ui:steer:$workerId:$intentKey"
        } else {
            "ui:steer:$workerId:${UUID.randomUUID()}"
        }
        val requestId = cache.requestIdForKey(key, "worker_steer")
        val (worker, connection) = router.run(paired.nodeId, paired.endpoints) { endpoint ->
            val connection = paired.toConnection(endpoint)
            gateway.connect(connection)
            gateway.steerWorker(connection, workerId, requestId, clean) to connection
        }
        return recordMutation(worker, connection)
    }

    suspend fun abortWorker(
        workerId: String,
        intentKey: String?,
        nodeId: String? = null,
    ): WorkerSummary {
        val paired = pairedForWorker(workerId, nodeId)
        val key = if (intentKey != null) {
            "ui:cancel:$workerId:$intentKey"
        } else {
            "ui:cancel:$workerId:${UUID.randomUUID()}"
        }
        val requestId = cache.requestIdForKey(key, "worker_abort")
        val (worker, connection) = router.run(paired.nodeId, paired.endpoints) { endpoint ->
            val connection = paired.toConnection(endpoint)
            gateway.connect(connection)
            gateway.abortWorker(connection, workerId, requestId) to connection
        }
        return recordMutation(worker, connection)
    }

    private suspend fun recordMutation(worker: WorkerSummary, connection: NodeConnection): WorkerSummary {
        val owner = cache.getPaired(connection.nodeId)
        if (!RemoteNodeCachePolicy.ownsCache(owner, connection.nodeId, connection.deviceId)) {
            throw ClientError("pairing_changed", "Agent Node pairing changed during the request.")
        }
        val current = workers.mergeMutation(connection.nodeId, worker)
        cache.trackWorkerMutation(owner!!, current)
        chat.upsertWorkerCard(current)
        workers.requestCatchUpCallback?.invoke()
        return current
    }

    private suspend fun resolvePaired(nodeId: String?): PairedNode {
        if (nodeId != null) {
            return cache.getPaired(nodeId)
                ?: throw ClientError("not_paired", "No Agent Node is paired.")
        }
        return cache.listPaired().firstOrNull()
            ?: throw ClientError("not_paired", "No Agent Node is paired.")
    }

    private suspend fun pairedForWorker(workerId: String, nodeId: String?): PairedNode {
        val resolved = nodeId ?: workers.nodeIdFor(workerId)
        if (resolved != null) {
            cache.getPaired(resolved)?.let { return it }
        }
        return cache.listPaired().firstOrNull()
            ?: throw ClientError("not_paired", "No Agent Node is paired.")
    }

    @SuppressLint("HardwareIds")
    private fun deviceName(): String {
        val manufacturer = Build.MANUFACTURER?.trim().orEmpty()
        val model = Build.MODEL?.trim().orEmpty()
        val combined = listOf(manufacturer, model)
            .filter { it.isNotEmpty() }
            .joinToString(" ")
        return combined.ifEmpty { "Android" }.take(100)
    }

    companion object {
        private const val MAX_MESSAGE_CHARS = 8000
    }
}
