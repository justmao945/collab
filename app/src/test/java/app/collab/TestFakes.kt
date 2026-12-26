package app.collab

import app.collab.data.IdempotencyStore
import app.collab.data.ServerDataStore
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
import app.collab.model.PairedServer
import app.collab.model.ProfileWriteRequest
import app.collab.model.ProjectInfo
import app.collab.model.WorkerCreateRequest
import app.collab.model.WorkerSnapshot
import app.collab.net.EventSocketHandle
import app.collab.net.EventSocketListener
import app.collab.net.ServerConnection
import app.collab.net.ServerGateway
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

class FakeServerDataStore(
    paired: PairedServer? = null,
    private val idempotency: IdempotencyStore = IdempotencyStore(FakeIdempotencyDao()),
) : ServerDataStore {
    var paired: PairedServer? = paired
    val projects = mutableListOf<ProjectInfo>()
    val profiles = mutableListOf<ChildProfile>()
    val workers = mutableListOf<WorkerSnapshot>()
    val requestKeys = mutableListOf<Pair<String, String>>()
    var catchUpRequests = 0
        private set

    override suspend fun getPaired(): PairedServer? = paired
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

class FakeServerGateway : ServerGateway {
    val calls = mutableListOf<String>()
    var projects: List<ProjectInfo> = emptyList()
    var models: List<ModelInfo> = emptyList()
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
            toolPolicy = draft.toolPolicy,
            defaultProjectId = draft.defaultProjectId,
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
            toolPolicy = draft.toolPolicy,
            defaultProjectId = draft.defaultProjectId,
            revision = 1,
        )
    }
    var archiveHandler: (String, Int) -> ChildProfile = { id, revision ->
        ChildProfile(id = id, archived = true, revision = revision + 1)
    }

    override suspend fun pair(qr: app.collab.net.QrPayload, deviceName: String): ServerConnection {
        calls += "pair:${qr.origin}:$deviceName"
        return ServerConnection(qr.origin, qr.spki, qr.name ?: "server", "device-1", "token-1")
    }
    override suspend fun getProjects(connection: ServerConnection): List<ProjectInfo> {
        calls += "getProjects"
        return projects
    }
    override suspend fun readProject(
        connection: ServerConnection,
        projectId: String,
        path: String,
        offset: Int,
        limit: Int,
    ): JsonObject {
        calls += "readProject:$projectId:$path:$offset:$limit"
        return readProjectResult
    }
    override suspend fun getCatalog(connection: ServerConnection): List<ModelInfo> {
        calls += "getCatalog"
        return models
    }
    override suspend fun getProfiles(connection: ServerConnection): List<ChildProfile> {
        calls += "getProfiles"
        return profiles
    }
    override suspend fun createProfile(
        connection: ServerConnection,
        draft: ProfileWriteRequest,
    ): ChildProfile {
        calls += "createProfile:${draft.name}"
        return createProfileHandler(draft)
    }
    override suspend fun updateProfile(
        connection: ServerConnection,
        id: String,
        draft: ProfileWriteRequest,
    ): ChildProfile {
        calls += "updateProfile:$id:${draft.revision}"
        return updateProfileHandler(id, draft)
    }
    override suspend fun archiveProfile(
        connection: ServerConnection,
        id: String,
        revision: Int,
    ): ChildProfile {
        calls += "archiveProfile:$id:$revision"
        return archiveHandler(id, revision)
    }
    override suspend fun getWorkers(connection: ServerConnection): List<WorkerSnapshot> {
        calls += "getWorkers"
        return workers
    }
    override suspend fun getWorker(connection: ServerConnection, id: String): WorkerSnapshot {
        calls += "getWorker:$id"
        return workers.firstOrNull { it.id == id } ?: WorkerSnapshot(id = id)
    }
    override suspend fun createWorker(
        connection: ServerConnection,
        request: WorkerCreateRequest,
    ): WorkerSnapshot {
        calls += "createWorker:${request.requestId}:${request.projectId}:${request.profileId}"
        return createWorkerHandler(request)
    }
    override suspend fun steerWorker(
        connection: ServerConnection,
        workerId: String,
        requestId: String,
        message: String,
    ): WorkerSnapshot {
        calls += "steerWorker:$workerId:$requestId:$message"
        return steerHandler(workerId, requestId, message)
    }
    override suspend fun abortWorker(
        connection: ServerConnection,
        workerId: String,
        requestId: String,
    ): WorkerSnapshot {
        calls += "abortWorker:$workerId:$requestId"
        return abortHandler(workerId, requestId)
    }
    override suspend fun getEvents(
        connection: ServerConnection,
        afterSeq: Long,
        epoch: String?,
        limit: Int,
    ): JsonObject {
        calls += "getEvents:$afterSeq:$epoch:$limit"
        return JsonObject(emptyMap())
    }
    override fun openEventsSocket(
        connection: ServerConnection,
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
