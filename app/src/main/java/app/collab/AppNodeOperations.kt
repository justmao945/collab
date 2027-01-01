package app.collab

import app.collab.model.NodeAgentDetail
import app.collab.model.NodeProvider
import app.collab.model.PairedNode
import app.collab.model.WorkerSummary

suspend fun AppContainer.pair(rawQr: String): Result<PairedNode> = runSuspending {
    requireNodeSession().pair(rawQr)
}

/** Local-only unpair of all nodes; clears remote caches and keeps local chat. */
suspend fun AppContainer.unpair(): Result<Unit> = runSuspending {
    requireNodeSession().unpair()
}

/** Local-only unpair of one node; local chat and other pairings stay intact. */
suspend fun AppContainer.unpair(nodeId: String): Result<Unit> = runSuspending {
    requireNodeSession().unpair(nodeId)
}

suspend fun AppContainer.syncNow(): Result<Unit> {
    val session = nodeSession ?: return Result.failure(ClientError("not_ready", "Sync is not ready."))
    return session.syncNow()
}

suspend fun AppContainer.fetchAgentDetail(
    agentId: String,
    nodeId: String? = null,
): Result<NodeAgentDetail> = runSuspending {
    requireNodeSession().getAgent(agentId, nodeId)
}

/** Provider key status from the Node, used by the child-tier model picker. */
suspend fun AppContainer.fetchNodeProviders(nodeId: String? = null): Result<List<NodeProvider>> =
    runSuspending {
        requireNodeSession().getProviders(nodeId)
    }

suspend fun AppContainer.steerWorker(
    workerId: String,
    message: String,
    intentKey: String? = null,
    nodeId: String? = null,
): Result<WorkerSummary> = runSuspending {
    requireNodeSession().steerWorker(workerId, message, intentKey, nodeId)
}

suspend fun AppContainer.abortWorker(
    workerId: String,
    intentKey: String? = null,
    nodeId: String? = null,
): Result<WorkerSummary> = runSuspending {
    requireNodeSession().abortWorker(workerId, intentKey, nodeId)
}
