package app.collab

import android.annotation.SuppressLint
import android.os.Build
import app.collab.data.ChatStore
import app.collab.data.NodeCacheStore
import app.collab.data.SettingsStore
import app.collab.data.WorkerSummaryStore
import app.collab.data.trackWorkerMutation
import app.collab.model.NodeAgentDetail
import app.collab.model.PairedNode
import app.collab.model.RemoteNodeCachePolicy
import app.collab.model.WorkerSummary
import app.collab.net.NodeConnection
import app.collab.net.NodeGateway
import app.collab.net.NodePairing
import app.collab.net.NodeSyncController
import app.collab.net.QrFormatException
import java.util.UUID

/** App-level Agent Node session operations: pairing, local unpair and worker mutations. */
class AppNodeSession(
    private val gateway: NodeGateway,
    private val cache: NodeCacheStore,
    private val workers: WorkerSummaryStore,
    private val chat: ChatStore,
    private val settings: SettingsStore,
    private val sync: NodeSyncController,
    private val clock: () -> Long,
) {
    private val pairing = NodePairing(gateway, cache, ::deviceName, clock)

    suspend fun pair(rawQr: String): PairedNode {
        val paired = try {
            pairing.pair(rawQr)
        } catch (e: QrFormatException) {
            throw ClientError("invalid_qr", e.message ?: "Invalid pairing QR code.")
        }
        settings.clearPairingResetNotice()
        return paired
    }

    /** Local-only unpair: clears credentials, tracking and remote caches; local chat is preserved. */
    suspend fun unpair() {
        pairing.unpair()
        workers.clear()
        sync.watchWorker(null)
        settings.clearPairingResetNotice()
    }

    suspend fun syncNow(): Result<Unit> = sync.refreshNow()

    suspend fun getAgent(agentId: String): NodeAgentDetail {
        val connection = pairedConnection()
        return gateway.getAgent(connection, agentId)
    }

    suspend fun steerWorker(
        workerId: String,
        message: String,
        intentKey: String?,
    ): WorkerSummary {
        val clean = message.trim()
        if (clean.isEmpty() || clean.length > MAX_MESSAGE_CHARS) {
            throw ClientError("invalid_input", "Steer message must be 1..8000 characters.")
        }
        val connection = pairedConnection()
        val key = if (intentKey != null) {
            "ui:steer:$workerId:$intentKey"
        } else {
            "ui:steer:$workerId:${UUID.randomUUID()}"
        }
        val requestId = cache.requestIdForKey(key, "worker_steer")
        val worker = gateway.steerWorker(connection, workerId, requestId, clean)
        return recordMutation(worker, connection)
    }

    suspend fun abortWorker(workerId: String, intentKey: String?): WorkerSummary {
        val connection = pairedConnection()
        val key = if (intentKey != null) {
            "ui:cancel:$workerId:$intentKey"
        } else {
            "ui:cancel:$workerId:${UUID.randomUUID()}"
        }
        val requestId = cache.requestIdForKey(key, "worker_abort")
        val worker = gateway.abortWorker(connection, workerId, requestId)
        return recordMutation(worker, connection)
    }

    private suspend fun recordMutation(worker: WorkerSummary, connection: NodeConnection): WorkerSummary {
        val owner = cache.getPaired()
        if (!RemoteNodeCachePolicy.ownsCache(owner, connection.nodeId, connection.deviceId)) {
            throw ClientError("pairing_changed", "Agent Node pairing changed during the request.")
        }
        val current = workers.mergeMutation(worker)
        cache.trackWorkerMutation(owner!!, current)
        chat.upsertWorkerCard(current)
        workers.requestCatchUpCallback?.invoke()
        return current
    }

    private suspend fun pairedConnection(): NodeConnection {
        val paired = cache.getPaired()
            ?: throw ClientError("not_paired", "No Agent Node is paired.")
        return NodeConnection(
            nodeId = paired.nodeId,
            origin = paired.origin,
            nodeName = paired.nodeName,
            deviceId = paired.deviceId,
            token = paired.token,
        )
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
