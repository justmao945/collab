package app.collab.data

import app.collab.db.CatalogDao
import app.collab.db.CollabDatabase
import app.collab.db.IdempotencyDao
import app.collab.db.IdempotencyEntity
import app.collab.db.ModelEntity
import app.collab.db.PairedServerDao
import app.collab.db.PairedServerEntity
import app.collab.db.ProfileDao
import app.collab.db.ProfileEntity
import app.collab.db.ProjectDao
import app.collab.db.ProjectEntity
import app.collab.db.SyncStateDao
import app.collab.db.SyncStateEntity
import app.collab.db.WorkerDao
import app.collab.db.WorkerEntity
import app.collab.model.ChildProfile
import app.collab.model.ModelInfo
import app.collab.model.PairedServer
import app.collab.model.ProjectInfo
import app.collab.model.WorkerSnapshot
import androidx.room.withTransaction
import java.util.UUID
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.builtins.serializer
import kotlinx.serialization.json.Json

data class SyncCursor(
    val epoch: String? = null,
    val lastSeq: Long = 0,
    val headSeq: Long = 0,
)

/** Narrow server-data surface consumed by Director tools; trivially fakeable on the JVM. */
interface ServerDataStore {
    suspend fun getPaired(): PairedServer?

    suspend fun requestIdForKey(key: String, kind: String): String

    suspend fun replaceProjects(projects: List<ProjectInfo>)

    suspend fun replaceProfiles(profiles: List<ChildProfile>)

    /** Sync/event update: replaces an existing worker in place or appends a genuinely new one. */
    suspend fun upsertWorker(worker: WorkerSnapshot)

    suspend fun getWorker(id: String): WorkerSnapshot?

    /**
     * Mutation-response update: inserts only when absent. Existing cached workers are authoritative
     * from ordered sync/events and are never overwritten by a potentially stale HTTP response.
     * Returns true when inserted.
     */
    suspend fun insertWorkerIfAbsent(worker: WorkerSnapshot): Boolean

    /** Requests an asynchronous sync catch-up; no-op in JVM fakes. */
    fun requestCatchUp() {}
}

/**
 * Applies an HTTP worker response without ever overwriting an existing cached worker. Returns the
 * authoritative current cache entry (inserted response when absent, existing entry when present).
 * A stale/different response for an existing worker requests an ordered sync catch-up.
 */
suspend fun ServerDataStore.mergeMutationWorker(worker: WorkerSnapshot): WorkerSnapshot {
    val before = getWorker(worker.id)
    val inserted = insertWorkerIfAbsent(worker)
    val current = getWorker(worker.id) ?: worker
    if (!inserted && before != worker) {
        requestCatchUp()
    }
    return current
}

/** Persistent requestId store keyed by operation; inserted before the network mutation. */
class IdempotencyStore(
    private val dao: IdempotencyDao,
    private val clock: () -> Long = System::currentTimeMillis,
) {
    suspend fun requestIdForKey(key: String, kind: String): String {
        dao.get(key)?.let { return it.requestId }
        val generated = UUID.randomUUID().toString()
        val inserted = dao.insert(
            IdempotencyEntity(
                key = key,
                requestId = generated,
                kind = kind,
                createdAt = clock(),
            ),
        )
        if (inserted != -1L) return generated
        return dao.get(key)?.requestId ?: generated
    }
}

/** Encrypted cache snapshots, paired server credentials, sync cursor and idempotency keys. */
class ServerCacheStore(
    private val db: CollabDatabase,
    private val clock: () -> Long = System::currentTimeMillis,
    private val json: Json = DefaultCacheJson,
) : ServerDataStore {
    private val idempotency = IdempotencyStore(db.idempotencyDao(), clock)
    private val pairedDao: PairedServerDao = db.pairedServerDao()
    private val catalogDao: CatalogDao = db.catalogDao()
    private val profileDao: ProfileDao = db.profileDao()
    private val workerDao: WorkerDao = db.workerDao()
    private val projectDao: ProjectDao = db.projectDao()
    private val syncStateDao: SyncStateDao = db.syncStateDao()
    private val idempotencyDao: IdempotencyDao = db.idempotencyDao()

    fun observePaired(): Flow<PairedServer?> = pairedDao.observe().map { it?.toModel() }

    fun observeModels(): Flow<List<ModelInfo>> = catalogDao.observeAll().map { rows ->
        rows.map { it.toModel() }
    }

    fun observeProfiles(): Flow<List<ChildProfile>> = profileDao.observeAll().map { rows ->
        rows.map { it.toModel() }
    }

    fun observeWorkers(): Flow<List<WorkerSnapshot>> = workerDao.observeAll().map { rows ->
        rows.map { it.toModel() }
    }

    fun observeProjects(): Flow<List<ProjectInfo>> = projectDao.observeAll().map { rows ->
        rows.map { ProjectInfo(it.id, it.name, it.allowWrite) }
    }

    fun observeActiveWorkerCount(): Flow<Int> = workerDao.observeActiveCount()

    override suspend fun getPaired(): PairedServer? = pairedDao.get()?.toModel()

    suspend fun savePaired(server: PairedServer) {
        pairedDao.put(
            PairedServerEntity(
                origin = server.origin,
                spki = server.spki,
                serverName = server.serverName,
                deviceId = server.deviceId,
                token = server.token,
                pairedAt = server.pairedAt,
            ),
        )
    }

    suspend fun clearPaired() {
        pairedDao.deleteAll()
    }

    suspend fun getModels(): List<ModelInfo> = catalogDao.getAll().map { it.toModel() }

    suspend fun replaceModels(models: List<ModelInfo>) {
        val now = clock()
        val rows = models.filter { it.alias.isNotBlank() }.map {
            ModelEntity(
                alias = it.alias,
                name = it.name.ifBlank { it.alias },
                provider = it.provider,
                modelId = it.modelId,
                effortsJson = json.encodeToString(ListSerializer(String.serializer()), it.efforts),
                defaultEffort = it.defaultEffort,
                updatedAt = now,
            )
        }
        catalogDao.deleteAll()
        catalogDao.insertAll(rows)
    }

    suspend fun getProfiles(): List<ChildProfile> = profileDao.getAll().map { it.toModel() }

    suspend fun getProfile(id: String): ChildProfile? = profileDao.getById(id)?.toModel()

    override suspend fun replaceProfiles(profiles: List<ChildProfile>) {
        val now = clock()
        profileDao.deleteAll()
        profileDao.upsertAll(profiles.map { it.toEntity(now) })
    }

    suspend fun upsertProfile(profile: ChildProfile) {
        profileDao.upsert(profile.toEntity(clock()))
    }

    suspend fun getWorkers(): List<WorkerSnapshot> = workerDao.getAll().map { it.toModel() }

    override suspend fun getWorker(id: String): WorkerSnapshot? = workerDao.getById(id)?.toModel()

    /** Replaces the cache with the server's authoritative snapshot order (index = list ordinal). */
    suspend fun replaceWorkers(workers: List<WorkerSnapshot>) {
        val now = clock()
        workerDao.deleteAll()
        workerDao.upsertAll(
            workers.mapIndexed { index, worker -> worker.toEntity(now, index) },
        )
    }

    override suspend fun upsertWorker(worker: WorkerSnapshot) {
        db.withTransaction {
            val existing = workerDao.getById(worker.id)
            val ordinal = existing?.listOrdinal ?: ((workerDao.maxOrdinal() ?: -1) + 1)
            workerDao.upsert(worker.toEntity(clock(), ordinal))
        }
    }

    override suspend fun insertWorkerIfAbsent(worker: WorkerSnapshot): Boolean =
        db.withTransaction {
            if (workerDao.getById(worker.id) != null) {
                false
            } else {
                val ordinal = (workerDao.maxOrdinal() ?: -1) + 1
                workerDao.upsert(worker.toEntity(clock(), ordinal))
                true
            }
        }

    override fun requestCatchUp() {
        requestCatchUpCallback?.invoke()
    }

    /** Set by AppContainer after the sync controller exists; schedules a non-blocking catch-up. */
    @Volatile
    var requestCatchUpCallback: (() -> Unit)? = null

    suspend fun getProjects(): List<ProjectInfo> = projectDao.getAll().map {
        ProjectInfo(it.id, it.name, it.allowWrite)
    }

    override suspend fun replaceProjects(projects: List<ProjectInfo>) {
        val now = clock()
        projectDao.deleteAll()
        projectDao.upsertAll(
            projects.filter { it.id.isNotBlank() }.map {
                ProjectEntity(id = it.id, name = it.name, allowWrite = it.allowWrite, updatedAt = now)
            },
        )
    }

    fun observeSyncCursor(): Flow<SyncCursor> = syncStateDao.observe().map { row ->
        if (row == null) SyncCursor() else SyncCursor(
            epoch = row.epoch,
            lastSeq = row.lastSeq,
            headSeq = row.headSeq,
        )
    }

    suspend fun getSyncCursor(): SyncCursor {
        val row = syncStateDao.get() ?: return SyncCursor()
        return SyncCursor(epoch = row.epoch, lastSeq = row.lastSeq, headSeq = row.headSeq)
    }

    suspend fun saveSyncCursor(cursor: SyncCursor) {
        syncStateDao.put(
            SyncStateEntity(
                epoch = cursor.epoch,
                lastSeq = cursor.lastSeq,
                headSeq = cursor.headSeq,
                updatedAt = clock(),
            ),
        )
    }

    suspend fun clearSyncCursor() {
        syncStateDao.deleteAll()
    }

    suspend fun clearServerCaches() {
        db.withTransaction {
            workerDao.deleteAll()
            profileDao.deleteAll()
            projectDao.deleteAll()
            catalogDao.deleteAll()
            syncStateDao.deleteAll()
        }
    }

    suspend fun replaceSnapshot(
        projects: List<ProjectInfo>,
        models: List<ModelInfo>,
        profiles: List<ChildProfile>,
        workers: List<WorkerSnapshot>,
        cursor: SyncCursor,
    ) {
        db.withTransaction {
            replaceProjects(projects)
            replaceModels(models)
            replaceProfiles(profiles)
            replaceWorkers(workers)
            saveSyncCursor(cursor)
        }
    }

    /**
     * Returns a stable requestId for [key]. The record is inserted before the network mutation so
     * retries after process death reuse the same idempotency key.
     */
    override suspend fun requestIdForKey(key: String, kind: String): String =
        idempotency.requestIdForKey(key, kind)

    private fun PairedServerEntity.toModel() = PairedServer(
        origin = origin,
        spki = spki,
        serverName = serverName,
        deviceId = deviceId,
        token = token,
        pairedAt = pairedAt,
    )

    private fun ModelEntity.toModel() = ModelInfo(
        alias = alias,
        name = name,
        provider = provider,
        modelId = modelId,
        efforts = runCatching {
            json.decodeFromString(ListSerializer(String.serializer()), effortsJson)
        }.getOrDefault(emptyList()),
        defaultEffort = defaultEffort,
    )

    private fun ChildProfile.toEntity(now: Long) = ProfileEntity(
        id = id,
        slug = slug,
        name = name,
        intendedUse = intendedUse,
        prompt = prompt,
        modelAlias = modelAlias,
        effort = effort,
        toolPolicy = toolPolicy,
        defaultProjectId = defaultProjectId,
        revision = revision,
        archived = archived,
        updatedAt = now,
    )

    private fun ProfileEntity.toModel() = ChildProfile(
        id = id,
        slug = slug,
        name = name,
        intendedUse = intendedUse,
        prompt = prompt,
        modelAlias = modelAlias,
        effort = effort,
        toolPolicy = toolPolicy,
        defaultProjectId = defaultProjectId,
        revision = revision,
        archived = archived,
    )

    private fun WorkerSnapshot.toEntity(now: Long, listOrdinal: Int) = WorkerEntity(
        id = id,
        projectId = projectId,
        profileId = profileId,
        profileRevision = profileRevision,
        name = name,
        modelAlias = modelAlias,
        modelName = modelName,
        effort = effort,
        toolPolicy = toolPolicy,
        brief = brief,
        status = status,
        currentActivity = currentActivity,
        turn = turn,
        createdAt = createdAt.takeIf { it > 0 } ?: now,
        updatedAt = updatedAt.takeIf { it > 0 } ?: now,
        result = result,
        error = error,
        changedPathsJson = json.encodeToString(ListSerializer(String.serializer()), changedPaths),
        testEvidenceJson = json.encodeToString(ListSerializer(String.serializer()), testEvidence),
        listOrdinal = listOrdinal,
    )

    private fun WorkerEntity.toModel() = WorkerSnapshot(
        id = id,
        projectId = projectId,
        profileId = profileId,
        profileRevision = profileRevision,
        name = name,
        modelAlias = modelAlias,
        modelName = modelName,
        effort = effort,
        toolPolicy = toolPolicy,
        brief = brief,
        status = status,
        currentActivity = currentActivity,
        turn = turn,
        createdAt = createdAt,
        updatedAt = updatedAt,
        result = result,
        error = error,
        changedPaths = runCatching {
            json.decodeFromString(ListSerializer(String.serializer()), changedPathsJson)
        }.getOrDefault(emptyList()),
        testEvidence = runCatching {
            json.decodeFromString(ListSerializer(String.serializer()), testEvidenceJson)
        }.getOrDefault(emptyList()),
    )

    companion object {
        val DefaultCacheJson = Json {
            ignoreUnknownKeys = true
            encodeDefaults = true
            explicitNulls = false
            isLenient = true
        }
    }
}
