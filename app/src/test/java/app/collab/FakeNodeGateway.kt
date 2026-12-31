package app.collab

import app.collab.model.NodeAgent
import app.collab.model.NodeAgentDetail
import app.collab.model.NodeConnection
import app.collab.model.NodeEndpoint
import app.collab.model.NodeInfo
import app.collab.model.NodeProvider
import app.collab.model.ProjectInfo
import app.collab.model.ProjectSearchRequest
import app.collab.model.ProjectSearchResult
import app.collab.model.WorkerCreateRequest
import app.collab.model.WorkerResult
import app.collab.model.WorkerSummary
import app.collab.net.NodeException
import app.collab.net.NodeGateway
import app.collab.net.QrPayload
import app.collab.net.WorkerPage
import kotlinx.serialization.json.JsonObject

class FakeNodeGateway : NodeGateway {
    val calls = mutableListOf<String>()
    var nodeInfo: NodeInfo = NodeInfo(
        nodeId = "node-1",
        nodeName = "Node One",
        version = "0.1.0",
        startedAt = "2026-01-01T00:00:00Z",
    )
    var getNodeHandler: (NodeConnection) -> NodeInfo = { nodeInfo }
    var nodeInfos: MutableMap<String, NodeInfo> = mutableMapOf()
    var nodeProjects: MutableMap<String, List<ProjectInfo>> = mutableMapOf()
    var nodeAgents: MutableMap<String, List<NodeAgent>> = mutableMapOf()
    var nodeWorkers: MutableMap<String, List<WorkerSummary>> = mutableMapOf()
    var projects: List<ProjectInfo> = emptyList()
    var agents: List<NodeAgent> = emptyList()
    var getProjectsHandler: (suspend () -> List<ProjectInfo>)? = null
    var getAgentsHandler: (suspend () -> List<NodeAgent>)? = null
    var agentDetails: Map<String, NodeAgentDetail> = emptyMap()
    var providers: List<NodeProvider> = emptyList()
    var workers: List<WorkerSummary> = emptyList()
    var getWorkerHandler: (suspend (String) -> WorkerSummary?)? = null
    var workerPages: List<WorkerPage>? = null
    var getWorkersHandler: (suspend (Boolean, String?, Int) -> WorkerPage)? = null
    var readProjectResult: JsonObject = JsonObject(emptyMap())
    var workerResults: MutableMap<String, WorkerResult> = mutableMapOf()
    var workerResultHandler: (suspend (NodeConnection, String) -> WorkerResult)? = null
    var projectSearchResult: ProjectSearchResult = ProjectSearchResult()
    var projectSearchHandler: (suspend (NodeConnection, ProjectSearchRequest) -> ProjectSearchResult)? = null
    var workerResultCalls: MutableList<Pair<String, String>> = mutableListOf()
    var projectSearchCalls: MutableList<ProjectSearchRequest> = mutableListOf()
    var pairHandler: (QrPayload, NodeEndpoint, String) -> NodeConnection = { qr, endpoint, _ ->
        NodeConnection(
            nodeId = qr.nodeId,
            nodeName = qr.name,
            deviceId = "device-1",
            token = "token-1",
            key = qr.key,
            endpoint = endpoint,
        )
    }
    val workerCreateRequests = mutableListOf<WorkerCreateRequest>()
    val workerCreateNodes = mutableListOf<String>()
    val workerLookups = mutableListOf<Pair<String, String>>()
    val workerSteerNodes = mutableListOf<String>()
    val workerAbortNodes = mutableListOf<String>()
    val readProjectNodes = mutableListOf<String>()
    var getWorkerConnectionHandler: (suspend (NodeConnection, String) -> WorkerSummary?)? = null
    var createWorkerHandler: (WorkerCreateRequest) -> WorkerSummary = { request ->
        WorkerSummary(
            id = "worker-${request.requestId.take(8)}",
            projectId = request.projectId,
            profileId = request.profileId,
            name = "Worker",
            status = "queued",
            createdAt = 1000,
            updatedAt = 1000,
        )
    }
    var steerHandler: (String, String, String) -> WorkerSummary = { workerId, _, message ->
        WorkerSummary(
            id = workerId,
            status = "running",
            currentActivity = message,
            updatedAt = 2000,
        )
    }
    var abortHandler: (String, String) -> WorkerSummary = { workerId, _ ->
        WorkerSummary(id = workerId, status = "cancelled", updatedAt = 3000)
    }

    override suspend fun pair(qr: QrPayload, endpoint: NodeEndpoint, deviceName: String): NodeConnection {
        calls += "pair:${qr.nodeId}:${endpoint.url}:$deviceName"
        return pairHandler(qr, endpoint, deviceName)
    }

    override suspend fun getNode(connection: NodeConnection): NodeInfo {
        calls += "getNode:${connection.nodeId}:${connection.endpoint.url}"
        return nodeInfos[connection.nodeId] ?: getNodeHandler(connection)
    }

    override suspend fun getProjects(connection: NodeConnection): List<ProjectInfo> {
        calls += "getProjects:${connection.nodeId}"
        return nodeProjects[connection.nodeId] ?: getProjectsHandler?.invoke() ?: projects
    }

    override suspend fun getAgents(connection: NodeConnection): List<NodeAgent> {
        calls += "getAgents:${connection.nodeId}"
        return nodeAgents[connection.nodeId] ?: getAgentsHandler?.invoke() ?: agents
    }

    override suspend fun getAgent(connection: NodeConnection, id: String): NodeAgentDetail {
        calls += "getAgent:$id"
        return agentDetails[id]
            ?: throw NodeException(404, "not_found", "Unknown child agent: $id")
    }

    override suspend fun getProviders(connection: NodeConnection): List<NodeProvider> {
        calls += "getProviders"
        return providers
    }

    override suspend fun readProject(
        connection: NodeConnection,
        projectId: String,
        path: String,
        offset: Int,
        limit: Int,
    ): JsonObject {
        calls += "readProject:$projectId:$path:$offset:$limit"
        readProjectNodes += connection.nodeId
        return readProjectResult
    }

    override suspend fun getWorkers(
        connection: NodeConnection,
        activeOnly: Boolean,
        after: String?,
        limit: Int,
    ): WorkerPage {
        calls += "getWorkers:$activeOnly:$after:$limit"
        nodeWorkers[connection.nodeId]?.let { list -> return WorkerPage(list, "") }
        getWorkersHandler?.let { handler -> return handler(activeOnly, after, limit) }
        val pages = workerPages
        if (pages != null) {
            val index = after?.toIntOrNull() ?: 0
            val page = pages.getOrElse(index) { WorkerPage(emptyList(), "") }
            val next = if (index + 1 < pages.size) (index + 1).toString() else ""
            return WorkerPage(page.workers, next)
        }
        return WorkerPage(workers, "")
    }

    override suspend fun getWorker(connection: NodeConnection, id: String): WorkerSummary {
        calls += "getWorker:$id"
        workerLookups += connection.nodeId to id
        getWorkerConnectionHandler?.let { handler -> handler(connection, id)?.let { return it } }
        getWorkerHandler?.let { handler -> handler(id)?.let { return it } }
        val nodeList = nodeWorkers[connection.nodeId]
        return nodeList?.firstOrNull { it.id == id }
            ?: workers.firstOrNull { it.id == id }
            ?: throw NodeException(404, "not_found", "Unknown worker: $id")
    }

    override suspend fun getWorkerResult(connection: NodeConnection, id: String): WorkerResult {
        calls += "getWorkerResult:$id"
        workerResultCalls += connection.nodeId to id
        workerResultHandler?.let { handler -> return handler(connection, id) }
        return workerResults[id] ?: throw NodeException(404, "not_found", "No result for worker $id")
    }

    override suspend fun searchProject(
        connection: NodeConnection,
        request: ProjectSearchRequest,
    ): ProjectSearchResult {
        calls += "searchProject:${request.kind}:${request.query}"
        projectSearchCalls += request
        projectSearchHandler?.let { handler -> return handler(connection, request) }
        return projectSearchResult
    }

    override suspend fun createWorker(
        connection: NodeConnection,
        request: WorkerCreateRequest,
    ): WorkerSummary {
        calls += "createWorker:${request.requestId}:${request.projectId}:${request.profileId}"
        workerCreateRequests += request
        workerCreateNodes += connection.nodeId
        return createWorkerHandler(request)
    }

    override suspend fun steerWorker(
        connection: NodeConnection,
        workerId: String,
        requestId: String,
        message: String,
    ): WorkerSummary {
        calls += "steerWorker:$workerId:$requestId:$message"
        workerSteerNodes += connection.nodeId
        return steerHandler(workerId, requestId, message)
    }

    override suspend fun abortWorker(
        connection: NodeConnection,
        workerId: String,
        requestId: String,
    ): WorkerSummary {
        calls += "abortWorker:$workerId:$requestId"
        workerAbortNodes += connection.nodeId
        return abortHandler(workerId, requestId)
    }
}
