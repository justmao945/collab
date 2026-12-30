package app.collab.director

import java.util.UUID
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/** One candidate Node where both the requested project and child-agent profile exist. */
data class NodeTaskCandidate(
    val nodeId: String,
    val nodeName: String,
    val projectId: String,
    val projectName: String,
    val profileId: String,
    val profileName: String,
)

/** Request shown in the app-level "Choose a node" dialog before a multi-node task create. */
data class PendingNodeSelectionRequest(
    val id: String,
    val candidates: List<NodeTaskCandidate>,
)

sealed interface NodeSelectionDecision {
    data class Selected(val nodeId: String) : NodeSelectionDecision
    data object Dismissed : NodeSelectionDecision
}

interface NodeSelectionConfirmation {
    suspend fun request(candidates: List<NodeTaskCandidate>): NodeSelectionDecision
}

/** Fail-closed default for tool unit tests or wiring without a UI bridge: never selects. */
object DismissNodeSelectionConfirmation : NodeSelectionConfirmation {
    override suspend fun request(candidates: List<NodeTaskCandidate>): NodeSelectionDecision =
        NodeSelectionDecision.Dismissed
}

/** Modeled on TaskCancelConfirmationCoordinator: one pending request, answered through UI state. */
class NodeSelectionConfirmationCoordinator : NodeSelectionConfirmation {
    private class Active(
        val request: PendingNodeSelectionRequest,
        val deferred: CompletableDeferred<NodeSelectionDecision>,
    )

    private val lock = Any()
    private var active: Active? = null
    private val _pending = MutableStateFlow<PendingNodeSelectionRequest?>(null)
    val pending: StateFlow<PendingNodeSelectionRequest?> = _pending.asStateFlow()

    override suspend fun request(candidates: List<NodeTaskCandidate>): NodeSelectionDecision {
        val request = PendingNodeSelectionRequest(
            id = UUID.randomUUID().toString(),
            candidates = candidates.toList(),
        )
        val deferred = CompletableDeferred<NodeSelectionDecision>()
        val previous = synchronized(lock) {
            val prior = active
            active = Active(request, deferred)
            _pending.value = request
            prior
        }
        previous?.deferred?.cancel()
        return try {
            deferred.await()
        } finally {
            synchronized(lock) {
                if (active?.request?.id == request.id) {
                    active = null
                    _pending.value = null
                }
            }
        }
    }

    fun select(requestId: String, nodeId: String): Boolean {
        val active = synchronized(lock) {
            active?.takeIf { it.request.id == requestId } ?: return false
        }
        if (active.request.candidates.none { it.nodeId == nodeId }) return false
        return active.deferred.complete(NodeSelectionDecision.Selected(nodeId))
    }

    fun dismiss(requestId: String): Boolean {
        val deferred = synchronized(lock) {
            active?.takeIf { it.request.id == requestId }?.deferred
        } ?: return false
        return deferred.complete(NodeSelectionDecision.Dismissed)
    }

    fun clear() {
        val previous = synchronized(lock) {
            val old = active
            active = null
            _pending.value = null
            old
        }
        previous?.deferred?.cancel()
    }
}

internal class MissingPairingException : Exception("No Agent Node is paired.")

/** Structured tool failure that may carry a candidate list rendered inside the error object. */
internal class ToolErrorException(
    val code: String,
    override val message: String,
    val candidates: List<JsonObject>? = null,
) : Exception(message)

internal fun NodeTaskCandidate.toComboJson(): JsonObject = buildJsonObject {
    put("nodeId", nodeId)
    put("nodeName", nodeName)
    put("profileId", profileId)
    put("projectId", projectId)
}
