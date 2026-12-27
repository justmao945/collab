package app.collab

import androidx.lifecycle.SavedStateHandle
import app.collab.net.NodeException
import app.collab.net.NodeTransportException
import app.collab.net.QrFormatException
import app.collab.net.QrPayloadParser
import app.collab.net.SyncStatus
import java.util.UUID
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch

/** Pairing, local unpair, manual sync and worker steer/abort intents split from the ViewModel. */
class NodeActionsController(
    private val container: AppContainer,
    private val scope: CoroutineScope,
    private val savedStateHandle: SavedStateHandle,
    private val state: () -> CollabUiState,
    private val update: ((CollabUiState) -> CollabUiState) -> Unit,
    private val setMessage: (UiText) -> Unit,
    private val errorText: (Throwable?) -> UiText,
    private val navigate: (AppRoute) -> Unit,
) {
    private val intentLock = Any()

    fun pairWithQr(raw: String) {
        if (state().pairing) return
        val scannedOrigin = runCatching { QrPayloadParser.parse(raw).origin }.getOrNull()
        update { it.copy(pairing = true, pairingOrigin = scannedOrigin, pairingError = null) }
        scope.launch {
            val result = container.pair(raw)
            if (result.isSuccess) {
                val paired = result.getOrThrow()
                update {
                    it.copy(
                        pairing = false,
                        pairingError = null,
                        pairedNode = paired,
                        message = UiText(R.string.node_pair_success, listOf(paired.nodeName)),
                    )
                }
                navigate(AppRoute.Node)
            } else {
                val error = result.exceptionOrNull()
                update { it.copy(pairing = false, pairingError = pairingError(error)) }
            }
        }
    }

    private fun pairingError(error: Throwable?): UiText = when {
        error is QrFormatException -> UiText(R.string.node_pair_invalid_qr)
        error is ClientError && error.code == "invalid_qr" -> UiText(R.string.node_pair_invalid_qr)
        error is NodeException -> when (error.code) {
            "invalid_pairing_code" -> UiText(R.string.node_pair_invalid_code)
            "device_limit_reached" -> UiText(R.string.node_pair_device_limit)
            "node_identity_mismatch" -> UiText(R.string.node_pair_identity_mismatch)
            else -> UiText(R.string.node_pair_failed, listOf(error.message.take(200)))
        }
        else -> UiText(
            R.string.node_pair_failed,
            listOf(error?.message?.take(200).orEmpty()),
        )
    }

    fun unpair() {
        scope.launch {
            val result = container.unpair()
            if (result.isSuccess) {
                update {
                    it.copy(
                        workers = emptyList(),
                        agents = emptyList(),
                        projects = emptyList(),
                        pairedNode = null,
                        nodeInfo = null,
                        syncStatus = SyncStatus(),
                    )
                }
                setMessage(UiText(R.string.node_unpair_done))
            } else {
                setMessage(errorText(result.exceptionOrNull()))
            }
        }
    }

    fun syncNow() {
        scope.launch {
            val result = container.syncNow()
            if (result.isSuccess) {
                setMessage(UiText(R.string.node_synced))
            } else {
                val error = result.exceptionOrNull()
                setMessage(
                    if (error is ClientError || error is IllegalStateException && error.message == "Not paired") {
                        errorText(error)
                    } else {
                        UiText(R.string.node_sync_failed, listOf(error?.message?.take(200).orEmpty()))
                    },
                )
            }
        }
    }

    fun onSteerDraftChanged(workerId: String, draft: String) {
        synchronized(intentLock) {
            val pending = pendingSteer(workerId) ?: return
            if (pending.second != draft) savedStateHandle.remove<String>(pendingSteerKey(workerId))
        }
    }

    fun steerWorker(workerId: String, message: String, onResult: (Boolean) -> Unit = {}) {
        val clean = message.trim()
        if (clean.isEmpty()) {
            onResult(false)
            return
        }
        // Same pending draft + payload retries reuse requestId; editing starts a new intent.
        val intentKey = synchronized(intentLock) {
            val pending = pendingSteer(workerId)
            if (pending != null && pending.second == clean) {
                pending.first
            } else {
                UUID.randomUUID().toString().also {
                    savedStateHandle[pendingSteerKey(workerId)] = "$it\n$clean"
                }
            }
        }
        scope.launch {
            val result = container.steerWorker(workerId, clean, intentKey)
            val error = result.exceptionOrNull()
            if (result.isSuccess || error !is NodeTransportException) clearPendingSteer(workerId, intentKey)
            if (result.isSuccess) {
                setMessage(UiText(R.string.worker_steer_sent))
            } else {
                setMessage(errorText(error))
            }
            onResult(result.isSuccess)
        }
    }

    fun abortWorker(workerId: String, onResult: (Boolean) -> Unit = {}) {
        val intentKey = synchronized(intentLock) {
            savedStateHandle.get<String>(pendingAbortKey(workerId))
                ?: UUID.randomUUID().toString().also {
                    savedStateHandle[pendingAbortKey(workerId)] = it
                }
        }
        scope.launch {
            val result = container.abortWorker(workerId, intentKey)
            val error = result.exceptionOrNull()
            if (result.isSuccess || error !is NodeTransportException) {
                synchronized(intentLock) {
                    if (savedStateHandle.get<String>(pendingAbortKey(workerId)) == intentKey) {
                        savedStateHandle.remove<String>(pendingAbortKey(workerId))
                    }
                }
            }
            if (result.isSuccess) {
                setMessage(UiText(R.string.worker_abort_sent))
            } else {
                setMessage(errorText(error))
            }
            onResult(result.isSuccess)
        }
    }

    private fun pendingSteerKey(workerId: String): String = "pending_steer:$workerId"

    private fun pendingAbortKey(workerId: String): String = "pending_abort:$workerId"

    private fun pendingSteer(workerId: String): Pair<String, String>? {
        val raw = savedStateHandle.get<String>(pendingSteerKey(workerId)) ?: return null
        val separator = raw.indexOf('\n')
        if (separator <= 0) return null
        return raw.substring(0, separator) to raw.substring(separator + 1)
    }

    private fun clearPendingSteer(workerId: String, intentKey: String) {
        synchronized(intentLock) {
            if (pendingSteer(workerId)?.first == intentKey) {
                savedStateHandle.remove<String>(pendingSteerKey(workerId))
            }
        }
    }
}
