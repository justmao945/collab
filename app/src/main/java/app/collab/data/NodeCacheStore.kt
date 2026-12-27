package app.collab.data

import app.collab.db.CatalogDao
import app.collab.db.CollabDatabase
import app.collab.db.IdempotencyDao
import app.collab.db.IdempotencyEntity
import app.collab.db.ModelEntity
import app.collab.db.PairedNodeDao
import app.collab.db.PairedNodeEntity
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
import app.collab.model.NodeIdentity
import app.collab.model.PairedNode
import app.collab.model.ProjectInfo
import app.collab.model.RemoteNodeCachePolicy
import app.collab.model.WorkerSnapshot
import app.collab.model.WorkerUsage
import androidx.room.withTransaction
import java.util.UUID
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.map
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.builtins.serializer
import kotlinx.serialization.json.Json

data class SyncCursor(
    val epoch: String? = null,
    val lastSeq: Long = 0,
    val headSeq: Long = 0,
)

/** Narrow Agent Node data surface consumed by Director tools; trivially fakeable on the JVM. */
interface NodeDataStore {
    suspend fun getPaired(): PairedNode?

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
suspend fun NodeDataStore.mergeMutationWorker(worker: WorkerSnapshot): WorkerSnapshot {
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

/** Encrypted cache snapshots, paired Agent Node credentials, sync cursor and idempotency keys. */
class NodeCacheStore(
    private val db: CollabDatabase,
    private val clock: () -> Long = System::currentTimeMillis,
    private val json: Json = DefaultCacheJson,
) : NodeDataStore {
    private val idempotency = IdempotencyStore(db.idempotencyDao(), clock)
    private val pairedDao: PairedNodeDao = db.pairedNodeDao()
    private val catalogDao: CatalogDao = db.catalogDao()
    private val profileDao: ProfileDao = db.profileDao()
    private val workerDao: WorkerDao = db.workerDao()
    private val projectDao: ProjectDao = db.projectDao()
    private val syncStateDao: SyncStateDao = db.syncStateDao()
    private val idempotencyDao: IdempotencyDao = db.idempotencyDao()

    fun observePaired(): Flow<PairedNode?> = pairedDao.observe().map { it?.toModel() }

    /** Remote data is exposed only while a Node is paired; stale unpaired rows stay hidden. */
    @OptIn(ExperimentalCoroutinesApi::class)
    private fun <T> observePairedCache(rows: Flow<List<T>>): Flow<List<T>> =
        pairedDao.observe().flatMapLatest { paired ->
            if (paired == null) flowOf(emptyList()) else rows
        }

    fun observeModels(): Flow<List<ModelInfo>> = observePairedCache(
        catalogDao.observeAll().map { rows -> rows.map { it.toModel() } },
    )

    fun observeProfiles(): Flow<List<ChildProfile>> = observePairedCache(
        profileDao.observeAll().map { rows -> rows.map { it.toModel() } },
    )

    fun observeWorkers(): Flow<List<WorkerSnapshot>> = observePairedCache(
        workerDao.observeAll().map { rows -> rows.map { it.toModel() } },
    )

    fun observeProjects(): Flow<List<ProjectInfo>> = observePairedCache(
        projectDao.observeAll().map { rows -> rows.map { ProjectInfo(it.id, it.name) } },
    )

    @OptIn(ExperimentalCoroutinesApi::class)
    fun observeActiveWorkerCount(): Flow<Int> = pairedDao.observe().flatMapLatest { paired ->
        if (paired == null) flowOf(0) else workerDao.observeActiveCount()
    }

    override suspend fun getPaired(): PairedNode? = pairedDao.get()?.toModel()

    /** Switching Nodes clears the previous Node's cache + cursor in the same transaction. */
    suspend fun savePaired(node: PairedNode) {
        db.withTransaction {
            val existing = pairedDao.get()?.toModel()
            if (RemoteNodeCachePolicy.shouldClearOnPair(existing, node)) {
                clearNodeCachesInternal()
            }
            pairedDao.put(
                PairedNodeEntity(
                    origin = node.origin,
                    nodeName = node.nodeName,
                    deviceId = node.deviceId,
                    token = node.token,
                    pairedAt = node.pairedAt,
                ),
            )
        }
    }

    /** Unpairing atomically removes the paired Node and all cached remote data. */
    suspend fun clearPaired() {
        db.withTransaction {
            pairedDao.deleteAll()
            clearNodeCachesInternal()
        }
    }

    suspend fun getModels(): List<ModelInfo> =
        RemoteNodeCachePolicy.visible(getPaired(), catalogDao.getAll().map { it.toModel() })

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

    suspend fun getProfiles(): List<ChildProfile> =
        RemoteNodeCachePolicy.visible(getPaired(), profileDao.getAll().map { it.toModel() })

    suspend fun getProfile(id: String): ChildProfile? =
        if (getPaired() == null) null else profileDao.getById(id)?.toModel()

    override suspend fun replaceProfiles(profiles: List<ChildProfile>) {
        val now = clock()
        profileDao.deleteAll()
        profileDao.upsertAll(profiles.map { it.toEntity(now) })
    }

    suspend fun upsertProfile(profile: ChildProfile) {
        profileDao.upsert(profile.toEntity(clock()))
    }

    suspend fun getWorkers(): List<WorkerSnapshot> =
        RemoteNodeCachePolicy.visible(getPaired(), workerDao.getAll().map { it.toModel() })

    override suspend fun getWorker(id: String): WorkerSnapshot? =
        if (getPaired() == null) null else workerDao.getById(id)?.toModel()

    /** Replaces the cache with the Agent Node's authoritative snapshot order (index = list ordinal). */
    suspend fun replaceWorkers(workers: List<WorkerSnapshot>) {
        val now = clock()
        workerDao.deleteAll()
        workerDao.upsertAll(
            workers.mapIndexed { index, worker -> worker.toEntity(now, index) },
        )
    }

    override suspend fun upsertWorker(worker: WorkerSnapshot) {
        db.withTransaction { upsertWorkerInternal(worker) }
    }

    private suspend fun upsertWorkerInternal(worker: WorkerSnapshot) {
        val existing = workerDao.getById(worker.id)
        val ordinal = existing?.listOrdinal ?: ((workerDao.maxOrdinal() ?: -1) + 1)
        workerDao.upsert(worker.toEntity(clock(), ordinal))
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

    suspend fun getProjects(): List<ProjectInfo> =
        RemoteNodeCachePolicy.visible(getPaired(), projectDao.getAll().map { ProjectInfo(it.id, it.name) })

    override suspend fun replaceProjects(projects: List<ProjectInfo>) {
        val now = clock()
        projectDao.deleteAll()
        projectDao.upsertAll(
            projects.filter { it.id.isNotBlank() }.map {
                ProjectEntity(id = it.id, name = it.name, updatedAt = now)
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

    suspend fun clearNodeCaches() {
        db.withTransaction { clearNodeCachesInternal() }
    }

    /** Clears cached remote data only while [identity] still owns the paired Node slot. */
    suspend fun clearNodeCachesOwnedBy(identity: NodeIdentity): Boolean = db.withTransaction {
        if (!RemoteNodeCachePolicy.ownsCache(getPaired(), identity.origin, identity.deviceId)) {
            return@withTransaction false
        }
        clearNodeCachesInternal()
        true
    }

    private suspend fun clearNodeCachesInternal() {
        workerDao.deleteAll()
        profileDao.deleteAll()
        projectDao.deleteAll()
        catalogDao.deleteAll()
        syncStateDao.deleteAll()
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

    /** Returns false without writing when the pairing changed while a snapshot was in flight. */
    suspend fun replaceSnapshotOwnedBy(
        identity: NodeIdentity,
        projects: List<ProjectInfo>,
        models: List<ModelInfo>,
        profiles: List<ChildProfile>,
        workers: List<WorkerSnapshot>,
        cursor: SyncCursor,
    ): Boolean = db.withTransaction {
        if (!RemoteNodeCachePolicy.ownsCache(getPaired(), identity.origin, identity.deviceId)) {
            return@withTransaction false
        }
        replaceProjects(projects)
        replaceModels(models)
        replaceProfiles(profiles)
        replaceWorkers(workers)
        saveSyncCursor(cursor)
        true
    }

    /** Event worker upsert guarded by the owning Node identity. */
    suspend fun upsertWorkerOwnedBy(identity: NodeIdentity, worker: WorkerSnapshot): Boolean {
        if (!RemoteNodeCachePolicy.ownsCache(getPaired(), identity.origin, identity.deviceId)) {
            return false
        }
        return db.withTransaction {
            if (!RemoteNodeCachePolicy.ownsCache(getPaired(), identity.origin, identity.deviceId)) {
                return@withTransaction false
            }
            upsertWorkerInternal(worker)
            true
        }
    }

    /** Sync cursor update guarded atomically by the owning Node identity. */
    suspend fun saveSyncCursorOwnedBy(identity: NodeIdentity, cursor: SyncCursor): Boolean = db.withTransaction {
        if (!RemoteNodeCachePolicy.ownsCache(getPaired(), identity.origin, identity.deviceId)) {
            return@withTransaction false
        }
        saveSyncCursor(cursor)
        true
    }

    /**
     * Returns a stable requestId for [key]. The record is inserted before the network mutation so
     * retries after process death reuse the same idempotency key.
     */
    override suspend fun requestIdForKey(key: String, kind: String): String =
        idempotency.requestIdForKey(key, kind)

    private fun PairedNodeEntity.toModel() = PairedNode(
        origin = origin,
        nodeName = nodeName,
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
        contextWindow = contextWindow,
        startedAt = startedAt,
        finishedAt = finishedAt,
        usageJson = json.encodeToString(WorkerUsage.serializer(), usage),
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
        brief = brief,
        status = status,
        currentActivity = currentActivity,
        turn = turn,
        contextWindow = contextWindow,
        createdAt = createdAt,
        updatedAt = updatedAt,
        startedAt = startedAt,
        finishedAt = finishedAt,
        usage = runCatching {
            json.decodeFromString(WorkerUsage.serializer(), usageJson)
        }.getOrDefault(WorkerUsage()),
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
