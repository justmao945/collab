package app.collab

import app.collab.data.IdempotencyStore
import app.collab.data.NodeDataStore
import app.collab.data.TrackedActiveWorkers
import app.collab.db.ContextCheckpointEntity
import app.collab.db.ContextDao
import app.collab.db.ContextEventEntity
import app.collab.db.DirectorTriggerDao
import app.collab.db.DirectorTriggerEntity
import app.collab.db.DocumentDao
import app.collab.db.DocumentEntity
import app.collab.db.DocumentSummary
import app.collab.db.DocumentVersionEntity
import app.collab.db.IdempotencyDao
import app.collab.db.IdempotencyEntity
import app.collab.db.PendingPromptDao
import app.collab.db.PendingPromptEntity
import app.collab.db.SettingEntity
import app.collab.db.SettingsDao
import app.collab.db.TimelineDao
import app.collab.db.TimelineMessageEntity
import app.collab.db.TodoDao
import app.collab.db.TodoEntity
import app.collab.db.TransactionRunner
import app.collab.model.NodeAgent
import app.collab.model.NodeIdentity
import app.collab.model.NodeInfo
import app.collab.model.NodeProvider
import app.collab.model.PairedNode
import app.collab.model.ProjectInfo
import app.collab.model.RemoteNodeCachePolicy
import app.collab.model.WorkerCreateRequest
import app.collab.model.WorkerSummary
import app.collab.net.NodeConnection
import app.collab.net.NodeException
import app.collab.model.NodeAgentDetail
import app.collab.net.NodeGateway
import app.collab.net.WorkerPage
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.map
import kotlinx.serialization.json.JsonObject

object InlineTestRunner : TransactionRunner {
    override suspend fun <T> run(block: suspend () -> T): T = block()
}

class FakeTodoDao : TodoDao {
    private val flow = MutableStateFlow<List<TodoEntity>>(emptyList())
    override fun observeAll(): Flow<List<TodoEntity>> = flow
    override suspend fun getAll(): List<TodoEntity> = flow.value.sortedWith(compareBy({ it.createdAt }, { it.id }))
    override suspend fun getById(id: String): TodoEntity? = flow.value.firstOrNull { it.id == id }
    override suspend fun upsert(todo: TodoEntity) {
        flow.value = flow.value.filterNot { it.id == todo.id } + todo
    }
    override suspend fun deleteById(id: String): Int {
        val before = flow.value.size
        flow.value = flow.value.filterNot { it.id == id }
        return before - flow.value.size
    }
}

class FakeDocumentDao : DocumentDao {
    private val documents = MutableStateFlow<List<DocumentEntity>>(emptyList())
    private val versions = MutableStateFlow<List<DocumentVersionEntity>>(emptyList())

    override fun observeSummaries(): Flow<List<DocumentSummary>> = documents.map { list -> list.map { it.toSummary() } }
    override suspend fun getSummaries(): List<DocumentSummary> = documents.value.sortedWith(compareByDescending<DocumentEntity> { it.updatedAt }.thenBy { it.id }).map { it.toSummary() }
    override suspend fun getAll(): List<DocumentEntity> = documents.value.sortedWith(compareByDescending<DocumentEntity> { it.updatedAt }.thenBy { it.id })
    override fun observeAll(): Flow<List<DocumentEntity>> = documents
    override suspend fun getById(id: String): DocumentEntity? = documents.value.firstOrNull { it.id == id }
    override suspend fun insert(document: DocumentEntity) {
        check(documents.value.none { it.id == document.id }) { "duplicate document" }
        documents.value = documents.value + document
    }
    override suspend fun updateIfVersion(
        id: String,
        title: String,
        content: String,
        newVersion: Int,
        expectedVersion: Int,
        updatedAt: Long,
    ): Int {
        val existing = documents.value.firstOrNull { it.id == id } ?: return 0
        if (existing.version != expectedVersion) return 0
        val updated = existing.copy(
            title = title,
            content = content,
            version = newVersion,
            updatedAt = updatedAt,
        )
        documents.value = documents.value.map { if (it.id == id) updated else it }
        return 1
    }
    override suspend fun deleteById(id: String): Int {
        val before = documents.value.size
        documents.value = documents.value.filterNot { it.id == id }
        return before - documents.value.size
    }
    override suspend fun insertVersion(version: DocumentVersionEntity) {
        versions.value = versions.value.filterNot {
            it.documentId == version.documentId && it.version == version.version
        } + version
    }
    override suspend fun getVersions(documentId: String): List<DocumentVersionEntity> =
        versions.value.filter { it.documentId == documentId }.sortedByDescending { it.version }
    override suspend fun deleteVersions(documentId: String) {
        versions.value = versions.value.filterNot { it.documentId == documentId }
    }

    private fun DocumentEntity.toSummary() = DocumentSummary(id, title, version, createdAt, updatedAt)
}

class FakeSettingsDao : SettingsDao {
    private val flow = MutableStateFlow<List<SettingEntity>>(emptyList())
    override fun observeAll(): Flow<List<SettingEntity>> = flow
    override suspend fun get(key: String): String? = flow.value.firstOrNull { it.key == key }?.value
    override suspend fun put(setting: SettingEntity) {
        flow.value = flow.value.filterNot { it.key == setting.key } + setting
    }
    override suspend fun delete(key: String) {
        flow.value = flow.value.filterNot { it.key == key }
    }
}

class FakeIdempotencyDao : IdempotencyDao {
    private val records = linkedMapOf<String, IdempotencyEntity>()
    override suspend fun get(key: String): IdempotencyEntity? = records[key]
    override suspend fun insert(record: IdempotencyEntity): Long {
        if (records.containsKey(record.key)) return -1L
        records[record.key] = record
        return records.size.toLong()
    }
    override suspend fun getRecord(key: String): IdempotencyEntity? = records[key]
}

class FakeTimelineDao : TimelineDao {
    private val flow = MutableStateFlow<List<TimelineMessageEntity>>(emptyList())
    override fun observeAll(): Flow<List<TimelineMessageEntity>> = flow
    override suspend fun getById(id: String): TimelineMessageEntity? = flow.value.firstOrNull { it.id == id }
    override suspend fun upsert(message: TimelineMessageEntity) {
        flow.value = flow.value.filterNot { it.id == message.id } + message
    }
    override suspend fun deleteById(id: String) {
        flow.value = flow.value.filterNot { it.id == id }
    }
    override suspend fun deleteAll() {
        flow.value = emptyList()
    }
}

class FakeContextStoreDao : ContextDao {
    private var checkpoint: ContextCheckpointEntity? = null
    private val events = mutableListOf<ContextEventEntity>()
    private var nextSeq = 1L

    override suspend fun getCheckpoint(): ContextCheckpointEntity? = checkpoint

    override suspend fun putCheckpoint(checkpoint: ContextCheckpointEntity) {
        this.checkpoint = checkpoint
    }

    override suspend fun getEvents(): List<ContextEventEntity> = events.sortedBy { it.seq }

    override suspend fun insertEvent(event: ContextEventEntity): Long {
        if (event.localId != null && events.any { it.localId == event.localId }) return -1L
        val stored = event.copy(seq = nextSeq++)
        events += stored
        return stored.seq
    }

    override suspend fun deleteEventsUpTo(seq: Long) {
        events.removeAll { it.seq <= seq }
    }

    override suspend fun deleteAllEvents() {
        events.clear()
    }
}

class FakePendingPromptDao : PendingPromptDao {
    private val prompts = linkedMapOf<String, PendingPromptEntity>()
    override suspend fun getAll(): List<PendingPromptEntity> = prompts.values.toList()
    override suspend fun getById(id: String): PendingPromptEntity? = prompts[id]
    override suspend fun getActive(): List<PendingPromptEntity> =
        prompts.values.filter { it.status == "pending" || it.status == "running" }
    override suspend fun upsert(prompt: PendingPromptEntity) {
        prompts[prompt.id] = prompt
    }
    override suspend fun updateStatus(id: String, status: String) {
        prompts[id]?.let { prompts[id] = it.copy(status = status) }
    }
    override suspend fun markRunningPending() {
        prompts.replaceAll { _, value ->
            if (value.status == "running") value.copy(status = "pending") else value
        }
    }
}

class FakeTriggerDao : DirectorTriggerDao {
    private val triggers = linkedMapOf<String, DirectorTriggerEntity>()
    override suspend fun insertIgnore(trigger: DirectorTriggerEntity): Long {
        if (triggers.containsKey(trigger.key)) return -1L
        triggers[trigger.key] = trigger
        return triggers.size.toLong()
    }
    override suspend fun get(key: String): DirectorTriggerEntity? = triggers[key]
    override suspend fun listUnconsumed(): List<DirectorTriggerEntity> =
        triggers.values.filter { it.consumedAt == null }.sortedBy { it.createdAt }
    override suspend fun markConsumed(key: String, at: Long) {
        triggers[key]?.let { triggers[key] = it.copy(consumedAt = at) }
    }
    override fun observeUnconsumedCount(): Flow<Int> = MutableStateFlow(0)
}

class FakeNodeDataStore(
    paired: PairedNode? = null,
    private val idempotency: IdempotencyStore = IdempotencyStore(FakeIdempotencyDao()),
) : NodeDataStore {
    var paired: PairedNode? = paired
    val projects = mutableListOf<ProjectInfo>()
    val agents = mutableListOf<NodeAgent>()
    val requestKeys = mutableListOf<Pair<String, String>>()
    var trackedActiveWorkers: TrackedActiveWorkers? = null

    override suspend fun getTrackedActiveWorkers(): TrackedActiveWorkers? = trackedActiveWorkers
    override suspend fun setTrackedActiveWorkers(value: TrackedActiveWorkers?) {
        trackedActiveWorkers = value
    }

    override suspend fun getPaired(): PairedNode? = paired
    override suspend fun requestIdForKey(key: String, kind: String): String {
        requestKeys += key to kind
        return idempotency.requestIdForKey(key, kind)
    }
    override suspend fun replaceProjectsOwnedBy(
        identity: NodeIdentity,
        projects: List<ProjectInfo>,
    ): Boolean {
        if (!RemoteNodeCachePolicy.ownsCache(paired, identity.nodeId, identity.deviceId)) return false
        this.projects.clear()
        this.projects += projects
        return true
    }
    override suspend fun replaceAgentsOwnedBy(
        identity: NodeIdentity,
        agents: List<NodeAgent>,
    ): Boolean {
        if (!RemoteNodeCachePolicy.ownsCache(paired, identity.nodeId, identity.deviceId)) return false
        this.agents.clear()
        this.agents += agents
        return true
    }
}

class FakeNodeGateway : NodeGateway {
    val calls = mutableListOf<String>()
    var nodeInfo: NodeInfo = NodeInfo(
        nodeId = "node-1",
        nodeName = "Node One",
        version = "0.1.0",
        startedAt = "2026-01-01T00:00:00Z",
    )
    var getNodeHandler: (NodeConnection) -> NodeInfo = { nodeInfo }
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
    var pairHandler: (app.collab.net.QrPayload, String) -> NodeConnection = { qr, deviceName ->
        NodeConnection(
            nodeId = qr.nodeId,
            origin = qr.origin,
            nodeName = qr.name,
            deviceId = "device-1",
            token = "token-1",
        )
    }
    val workerCreateRequests = mutableListOf<WorkerCreateRequest>()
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

    override suspend fun pair(qr: app.collab.net.QrPayload, deviceName: String): NodeConnection {
        calls += "pair:${qr.nodeId}:${qr.origin}:$deviceName"
        return pairHandler(qr, deviceName)
    }

    override suspend fun getNode(connection: NodeConnection): NodeInfo {
        calls += "getNode:${connection.nodeId}:${connection.origin}"
        return getNodeHandler(connection)
    }

    override suspend fun getProjects(connection: NodeConnection): List<ProjectInfo> {
        calls += "getProjects"
        return getProjectsHandler?.invoke() ?: projects
    }

    override suspend fun getAgents(connection: NodeConnection): List<NodeAgent> {
        calls += "getAgents"
        return getAgentsHandler?.invoke() ?: agents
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
        return readProjectResult
    }

    override suspend fun getWorkers(
        connection: NodeConnection,
        activeOnly: Boolean,
        after: String?,
        limit: Int,
    ): WorkerPage {
        calls += "getWorkers:$activeOnly:$after:$limit"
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
        getWorkerHandler?.let { handler -> handler(id)?.let { return it } }
        return workers.firstOrNull { it.id == id }
            ?: throw NodeException(404, "not_found", "Unknown worker: $id")
    }

    override suspend fun createWorker(
        connection: NodeConnection,
        request: WorkerCreateRequest,
    ): WorkerSummary {
        calls += "createWorker:${request.requestId}:${request.projectId}:${request.profileId}"
        workerCreateRequests += request
        return createWorkerHandler(request)
    }

    override suspend fun steerWorker(
        connection: NodeConnection,
        workerId: String,
        requestId: String,
        message: String,
    ): WorkerSummary {
        calls += "steerWorker:$workerId:$requestId:$message"
        return steerHandler(workerId, requestId, message)
    }

    override suspend fun abortWorker(
        connection: NodeConnection,
        workerId: String,
        requestId: String,
    ): WorkerSummary {
        calls += "abortWorker:$workerId:$requestId"
        return abortHandler(workerId, requestId)
    }
}
