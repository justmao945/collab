package app.collab

import app.collab.data.IdempotencyStore
import app.collab.data.NodeDataStore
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
import app.collab.model.ChildProfile
import app.collab.model.ModelInfo
import app.collab.model.ModelWriteRequest
import app.collab.model.NodeDevice
import app.collab.model.NodeLogEntry
import app.collab.model.NodeModel
import app.collab.model.NodeProvider
import app.collab.model.NodeSettings
import app.collab.model.NodeSettingsWriteRequest
import app.collab.model.PairedNode
import app.collab.model.ProfileWriteRequest
import app.collab.model.ProjectDetail
import app.collab.model.ProjectInfo
import app.collab.model.ProjectWriteRequest
import app.collab.model.WorkerCreateRequest
import app.collab.model.WorkerSnapshot
import app.collab.net.EventSocketHandle
import app.collab.net.EventSocketListener
import app.collab.net.NodeConnection
import app.collab.net.NodeException
import app.collab.net.NodeGateway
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
    val profiles = mutableListOf<ChildProfile>()
    val workers = mutableListOf<WorkerSnapshot>()
    val requestKeys = mutableListOf<Pair<String, String>>()
    var catchUpRequests = 0
        private set

    override suspend fun getPaired(): PairedNode? = paired
    override suspend fun requestIdForKey(key: String, kind: String): String {
        requestKeys += key to kind
        return idempotency.requestIdForKey(key, kind)
    }
    override suspend fun replaceProjects(projects: List<ProjectInfo>) {
        this.projects.clear()
        this.projects += projects
    }
    override suspend fun replaceProfiles(profiles: List<ChildProfile>) {
        this.profiles.clear()
        this.profiles += profiles
    }
    override suspend fun upsertWorker(worker: WorkerSnapshot) {
        val index = workers.indexOfFirst { it.id == worker.id }
        if (index >= 0) {
            workers[index] = worker
        } else {
            workers += worker
        }
    }
    override suspend fun getWorker(id: String): WorkerSnapshot? = workers.firstOrNull { it.id == id }
    override suspend fun insertWorkerIfAbsent(worker: WorkerSnapshot): Boolean {
        if (workers.any { it.id == worker.id }) return false
        workers += worker
        return true
    }
    override fun requestCatchUp() {
        catchUpRequests++
    }
}

class FakeNodeGateway : NodeGateway {
    val calls = mutableListOf<String>()
    var projects: List<ProjectInfo> = emptyList()
    var models: List<ModelInfo> = emptyList()
    var projectDetails: List<ProjectDetail> = emptyList()
    var nodeModels: List<NodeModel> = emptyList()
    var nodeSettings: NodeSettings = NodeSettings(revision = 1)
    var providers: List<NodeProvider> = emptyList()
    var devices: List<NodeDevice> = emptyList()
    var logs: List<NodeLogEntry> = emptyList()
    var profiles: List<ChildProfile> = emptyList()
    var workers: List<WorkerSnapshot> = emptyList()
    var readProjectResult: JsonObject = JsonObject(emptyMap())
    var createWorkerHandler: (WorkerCreateRequest) -> WorkerSnapshot = { request ->
        WorkerSnapshot(
            id = "worker-${request.requestId.take(8)}",
            projectId = request.projectId,
            profileId = request.profileId,
            name = "Worker",
            modelAlias = request.modelAlias.orEmpty(),
            modelName = "Model",
            effort = request.effort.orEmpty(),
            brief = request.brief,
            status = "queued",
            createdAt = 1000,
            updatedAt = 1000,
        )
    }
    var steerHandler: (String, String, String) -> WorkerSnapshot = { workerId, requestId, message ->
        WorkerSnapshot(
            id = workerId,
            status = "running",
            currentActivity = message,
            updatedAt = 2000,
        )
    }
    var abortHandler: (String, String) -> WorkerSnapshot = { workerId, _ ->
        WorkerSnapshot(id = workerId, status = "cancelled", updatedAt = 3000)
    }
    var updateProfileHandler: (String, ProfileWriteRequest) -> ChildProfile = { id, draft ->
        ChildProfile(
            id = id,
            slug = draft.slug.orEmpty(),
            name = draft.name,
            intendedUse = draft.intendedUse,
            prompt = draft.prompt,
            modelAlias = draft.modelAlias,
            effort = draft.effort,
            revision = (draft.revision ?: 0) + 1,
        )
    }
    var createProfileHandler: (ProfileWriteRequest) -> ChildProfile = { draft ->
        ChildProfile(
            id = "profile-new",
            slug = draft.slug ?: "new-profile",
            name = draft.name,
            intendedUse = draft.intendedUse,
            prompt = draft.prompt,
            modelAlias = draft.modelAlias,
            effort = draft.effort,
            revision = 1,
        )
    }
    var archiveHandler: (String, Int) -> ChildProfile = { id, revision ->
        ChildProfile(id = id, archived = true, revision = revision + 1)
    }

    override suspend fun pair(qr: app.collab.net.QrPayload, deviceName: String): NodeConnection {
        calls += "pair:${qr.origin}:$deviceName"
        return NodeConnection(qr.origin, qr.name ?: "node", "device-1", "token-1")
    }
    override suspend fun getProjects(connection: NodeConnection): List<ProjectInfo> {
        calls += "getProjects"
        return projects
    }
    override suspend fun getProjectDetails(connection: NodeConnection): List<ProjectDetail> {
        calls += "getProjectDetails"
        return projectDetails
    }
    override suspend fun getProjectDetail(connection: NodeConnection, id: String): ProjectDetail {
        calls += "getProjectDetail:$id"
        return projectDetails.firstOrNull { it.id == id }
            ?: throw NodeException(404, "project_not_found", "project not found")
    }
    override suspend fun createProject(
        connection: NodeConnection,
        draft: ProjectWriteRequest,
    ): ProjectDetail {
        calls += "createProject:${draft.id}"
        val created = ProjectDetail(
            id = draft.id.orEmpty(),
            name = draft.name,
            root = draft.root,
            maxWorkers = draft.maxWorkers,
            revision = 1,
        )
        projectDetails = projectDetails + created
        projects = projects + ProjectInfo(created.id, created.name)
        return created
    }
    override suspend fun updateProject(
        connection: NodeConnection,
        id: String,
        draft: ProjectWriteRequest,
    ): ProjectDetail {
        calls += "updateProject:$id:${draft.revision}"
        val existing = projectDetails.firstOrNull { it.id == id }
            ?: throw NodeException(404, "project_not_found", "project not found")
        val updated = existing.copy(
            name = draft.name,
            root = draft.root,
            maxWorkers = draft.maxWorkers,
            revision = existing.revision + 1,
        )
        projectDetails = projectDetails.map { if (it.id == id) updated else it }
        projects = projects.map { if (it.id == id) ProjectInfo(id, updated.name) else it }
        return updated
    }
    override suspend fun deleteProject(connection: NodeConnection, id: String, revision: Int) {
        calls += "deleteProject:$id:$revision"
        projectDetails = projectDetails.filterNot { it.id == id }
        projects = projects.filterNot { it.id == id }
    }
    override suspend fun getNodeSettings(connection: NodeConnection): NodeSettings {
        calls += "getNodeSettings"
        return nodeSettings
    }
    override suspend fun updateNodeSettings(
        connection: NodeConnection,
        request: NodeSettingsWriteRequest,
    ): NodeSettings {
        calls += "updateNodeSettings:${request.revision}"
        nodeSettings = nodeSettings.copy(
            nodeName = request.nodeName,
            publicOrigin = request.publicOrigin,
            limits = request.limits,
            revision = request.revision + 1,
        )
        return nodeSettings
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
    override suspend fun getModels(connection: NodeConnection): List<ModelInfo> {
        calls += "getModels"
        return models
    }
    override suspend fun getModelDetails(connection: NodeConnection): List<NodeModel> {
        calls += "getModelDetails"
        return nodeModels
    }
    override suspend fun getModelDetail(connection: NodeConnection, alias: String): NodeModel {
        calls += "getModelDetail:$alias"
        return nodeModels.firstOrNull { it.alias == alias }
            ?: throw NodeException(404, "model_not_found", "model not found")
    }
    override suspend fun createModel(
        connection: NodeConnection,
        draft: ModelWriteRequest,
    ): NodeModel {
        calls += "createModel:${draft.alias}"
        val created = NodeModel(
            alias = draft.alias.orEmpty(),
            name = draft.name,
            provider = draft.provider,
            modelId = draft.modelId,
            efforts = draft.efforts,
            defaultEffort = draft.defaultEffort,
            revision = 1,
        )
        nodeModels = nodeModels + created
        return created
    }
    override suspend fun updateModel(
        connection: NodeConnection,
        alias: String,
        draft: ModelWriteRequest,
    ): NodeModel {
        calls += "updateModel:$alias:${draft.revision}"
        val existing = nodeModels.firstOrNull { it.alias == alias }
            ?: throw NodeException(404, "model_not_found", "model not found")
        val updated = existing.copy(
            name = draft.name,
            provider = draft.provider,
            modelId = draft.modelId,
            efforts = draft.efforts,
            defaultEffort = draft.defaultEffort,
            revision = existing.revision + 1,
        )
        nodeModels = nodeModels.map { if (it.alias == alias) updated else it }
        return updated
    }
    override suspend fun deleteModel(connection: NodeConnection, alias: String, revision: Int) {
        calls += "deleteModel:$alias:$revision"
        nodeModels = nodeModels.filterNot { it.alias == alias }
    }
    override suspend fun getProfiles(connection: NodeConnection): List<ChildProfile> {
        calls += "getProfiles"
        return profiles
    }
    override suspend fun createProfile(
        connection: NodeConnection,
        draft: ProfileWriteRequest,
    ): ChildProfile {
        calls += "createProfile:${draft.name}"
        return createProfileHandler(draft)
    }
    override suspend fun updateProfile(
        connection: NodeConnection,
        id: String,
        draft: ProfileWriteRequest,
    ): ChildProfile {
        calls += "updateProfile:$id:${draft.revision}"
        return updateProfileHandler(id, draft)
    }
    override suspend fun archiveProfile(
        connection: NodeConnection,
        id: String,
        revision: Int,
    ): ChildProfile {
        calls += "archiveProfile:$id:$revision"
        return archiveHandler(id, revision)
    }
    override suspend fun getProviders(connection: NodeConnection): List<NodeProvider> {
        calls += "getProviders"
        return providers
    }
    override suspend fun setProviderKey(
        connection: NodeConnection,
        id: String,
        apiKey: String,
    ): NodeProvider {
        calls += "setProviderKey:$id"
        val existing = providers.firstOrNull { it.id == id }
            ?: NodeProvider(id = id, name = id, configured = false)
        val updated = existing.copy(configured = true)
        providers = providers.filterNot { it.id == id } + updated
        return updated
    }
    override suspend fun clearProviderKey(connection: NodeConnection, id: String): NodeProvider {
        calls += "clearProviderKey:$id"
        val existing = providers.firstOrNull { it.id == id }
            ?: NodeProvider(id = id, name = id, configured = false)
        val updated = existing.copy(configured = false)
        providers = providers.filterNot { it.id == id } + updated
        return updated
    }
    override suspend fun getDevices(connection: NodeConnection): List<NodeDevice> {
        calls += "getDevices"
        return devices
    }
    override suspend fun getLogs(connection: NodeConnection, limit: Int): List<NodeLogEntry> {
        calls += "getLogs:$limit"
        return logs
    }
    override suspend fun getWorkers(connection: NodeConnection): List<WorkerSnapshot> {
        calls += "getWorkers"
        return workers
    }
    override suspend fun getWorker(connection: NodeConnection, id: String): WorkerSnapshot {
        calls += "getWorker:$id"
        return workers.firstOrNull { it.id == id } ?: WorkerSnapshot(id = id)
    }
    override suspend fun createWorker(
        connection: NodeConnection,
        request: WorkerCreateRequest,
    ): WorkerSnapshot {
        calls += "createWorker:${request.requestId}:${request.projectId}:${request.profileId}"
        return createWorkerHandler(request)
    }
    override suspend fun steerWorker(
        connection: NodeConnection,
        workerId: String,
        requestId: String,
        message: String,
    ): WorkerSnapshot {
        calls += "steerWorker:$workerId:$requestId:$message"
        return steerHandler(workerId, requestId, message)
    }
    override suspend fun abortWorker(
        connection: NodeConnection,
        workerId: String,
        requestId: String,
    ): WorkerSnapshot {
        calls += "abortWorker:$workerId:$requestId"
        return abortHandler(workerId, requestId)
    }
    override suspend fun getEvents(
        connection: NodeConnection,
        afterSeq: Long,
        epoch: String?,
        limit: Int,
    ): JsonObject {
        calls += "getEvents:$afterSeq:$epoch:$limit"
        return JsonObject(emptyMap())
    }
    override fun openEventsSocket(
        connection: NodeConnection,
        afterSeq: Long,
        epoch: String?,
        listener: EventSocketListener,
    ): EventSocketHandle {
        calls += "openEventsSocket:$afterSeq:$epoch"
        return object : EventSocketHandle {
            override fun close() = Unit
        }
    }
}
