package app.collab.data

import app.collab.db.CatalogDao
import app.collab.db.CollabDatabase
import app.collab.db.IdempotencyDao
import app.collab.db.IdempotencyEntity
import app.collab.db.PairedNodeDao
import app.collab.db.PairedNodeEntity
import app.collab.db.ProfileDao
import app.collab.db.ProfileEntity
import app.collab.db.ProjectDao
import app.collab.db.ProjectEntity
import app.collab.db.SettingEntity
import app.collab.db.SettingsDao
import app.collab.db.SyncStateDao
import app.collab.db.WorkerDao
import app.collab.model.NodeAgent
import app.collab.model.NodeIdentity
import app.collab.model.PairedNode
import app.collab.model.ProjectInfo
import app.collab.model.RemoteNodeCachePolicy
import app.collab.net.NodeJson
import androidx.room.withTransaction
import java.util.UUID
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.map

/** Narrow pairing credential surface so rescan/pair rules are testable without Room. */
interface PairingStore {
    suspend fun getPaired(): PairedNode?

    suspend fun savePaired(node: PairedNode)

    suspend fun clearPaired()
}

/** Narrow sync cache surface consumed by the polling controller; trivially fakeable on JVM. */
interface NodeSyncCache {
    suspend fun getPaired(): PairedNode?

    suspend fun replaceRemoteDataOwnedBy(
        identity: NodeIdentity,
        projects: List<ProjectInfo>,
        agents: List<NodeAgent>,
    ): Boolean
}

/** Narrow Agent Node data surface consumed by Director tools; trivially fakeable on JVM. */
interface NodeDataStore : WorkerActivityTracker {
    suspend fun getPaired(): PairedNode?

    suspend fun requestIdForKey(key: String, kind: String): String

    suspend fun replaceProjectsOwnedBy(identity: NodeIdentity, projects: List<ProjectInfo>): Boolean

    suspend fun replaceAgentsOwnedBy(identity: NodeIdentity, agents: List<NodeAgent>): Boolean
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

/**
 * Encrypted read-only caches and paired credentials. Room v7 schema is unchanged: nodeId lives in
 * the existing settings table next to paired_node, transactionally, and old remote Worker/Model/
 * Sync rows are cleared/ignored without deleting local chat.
 */
class NodeCacheStore(
    private val db: CollabDatabase,
    private val clock: () -> Long = System::currentTimeMillis,
) : NodeDataStore, PairingStore, NodeSyncCache {
    private val idempotency = IdempotencyStore(db.idempotencyDao(), clock)
    private val pairedDao: PairedNodeDao = db.pairedNodeDao()
    private val settingsDao: SettingsDao = db.settingsDao()
    private val catalogDao: CatalogDao = db.catalogDao()
    private val profileDao: ProfileDao = db.profileDao()
    private val workerDao: WorkerDao = db.workerDao()
    private val projectDao: ProjectDao = db.projectDao()
    private val syncStateDao: SyncStateDao = db.syncStateDao()

    fun observePaired(): Flow<PairedNode?> =
        combine(pairedDao.observe(), settingsDao.observeAll()) { row, settings ->
            val nodeId = settings.firstOrNull { it.key == KEY_NODE_ID }?.value?.trim().orEmpty()
            row?.toModel(nodeId)
        }

    /** True while a pre-cutover paired_node row exists without a nodeId; re-pair is required. */
    fun observeLegacyPairing(): Flow<Boolean> =
        combine(pairedDao.observe(), settingsDao.observeAll()) { row, settings ->
            val nodeId = settings.firstOrNull { it.key == KEY_NODE_ID }?.value?.trim().orEmpty()
            row != null && nodeId.isBlank()
        }

    fun observeProjects(): Flow<List<ProjectInfo>> =
        observePairedCache(projectDao.observeAll().map { rows ->
            rows.map { ProjectInfo(id = it.id, name = it.name) }
        })

    fun observeAgents(): Flow<List<NodeAgent>> =
        observePairedCache(profileDao.observeAll().map { rows -> rows.map { it.toModel() } })

    override suspend fun getTrackedActiveWorkers(): TrackedActiveWorkers? = readTrackedActive()

    override suspend fun setTrackedActiveWorkers(value: TrackedActiveWorkers?) {
        writeTrackedActive(value)
    }

    override suspend fun updateTrackedActiveWorkers(
        paired: PairedNode,
        transform: (Set<String>) -> Set<String>,
    ): TrackedActiveWorkers? = db.withTransaction {
        if (!RemoteNodeCachePolicy.ownsCache(getPaired(), paired.nodeId, paired.deviceId)) {
            return@withTransaction null
        }
        val identity = RemoteNodeCachePolicy.identity(paired)
        val existing = readTrackedActive()
            ?.takeIf { it.nodeId == identity.nodeId && it.deviceId == identity.deviceId }
            ?.workerIds
            .orEmpty()
        val next = TrackedActiveWorkers(
            nodeId = identity.nodeId,
            deviceId = identity.deviceId,
            workerIds = transform(existing),
        )
        writeTrackedActive(next)
        next
    }

    private suspend fun readTrackedActive(): TrackedActiveWorkers? {
        val raw = settingsDao.get(KEY_TRACKED_ACTIVE_WORKERS) ?: return null
        return runCatching {
            NodeJson.decodeFromString(TrackedActiveWorkers.serializer(), raw)
        }.getOrNull()
    }

    private suspend fun writeTrackedActive(value: TrackedActiveWorkers?) {
        if (value == null) {
            settingsDao.delete(KEY_TRACKED_ACTIVE_WORKERS)
        } else {
            settingsDao.put(
                SettingEntity(
                    KEY_TRACKED_ACTIVE_WORKERS,
                    NodeJson.encodeToString(TrackedActiveWorkers.serializer(), value),
                ),
            )
        }
    }

    private fun <T> observePairedCache(rows: Flow<List<T>>): Flow<List<T>> =
        combine(observePaired(), rows) { paired, list ->
            RemoteNodeCachePolicy.visible(paired, list)
        }

    override suspend fun getPaired(): PairedNode? {
        val row = pairedDao.get() ?: return null
        val nodeId = settingsDao.get(KEY_NODE_ID)?.trim().orEmpty()
        return row.toModel(nodeId)
    }

    /** Switching nodeId/deviceId (or replacing legacy pairing) clears remote caches, never local chat. */
    override suspend fun savePaired(node: PairedNode) {
        require(node.nodeId.isNotBlank()) { "nodeId is required" }
        db.withTransaction {
            val existingRow = pairedDao.get()
            val existingNodeId = settingsDao.get(KEY_NODE_ID)?.trim().orEmpty()
            val existing = existingRow?.toModel(existingNodeId)
            if (existingRow == null) {
                // First pairing: never inherit orphaned tracking metadata, but keep preloaded caches.
                settingsDao.delete(KEY_TRACKED_ACTIVE_WORKERS)
            } else if (existing == null || RemoteNodeCachePolicy.shouldClearOnPair(existing, node)) {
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
            settingsDao.put(SettingEntity(KEY_NODE_ID, node.nodeId.trim()))
        }
    }

    /** Local unpair only: removes pairing, nodeId metadata and remote caches; local chat stays. */
    override suspend fun clearPaired() {
        db.withTransaction {
            pairedDao.deleteAll()
            settingsDao.delete(KEY_NODE_ID)
            clearNodeCachesInternal()
        }
    }

    /** Clears legacy persisted Worker/Model/Sync rows while preserving live project/agent caches. */
    suspend fun clearLegacyRemoteCaches() {
        db.withTransaction {
            workerDao.deleteAll()
            catalogDao.deleteAll()
            syncStateDao.deleteAll()
        }
    }

    suspend fun clearNodeCaches() {
        db.withTransaction { clearNodeCachesInternal() }
    }

    private suspend fun clearNodeCachesInternal() {
        settingsDao.delete(KEY_TRACKED_ACTIVE_WORKERS)
        workerDao.deleteAll()
        profileDao.deleteAll()
        projectDao.deleteAll()
        catalogDao.deleteAll()
        syncStateDao.deleteAll()
    }

    override suspend fun replaceProjectsOwnedBy(
        identity: NodeIdentity,
        projects: List<ProjectInfo>,
    ): Boolean = db.withTransaction {
        if (!owns(identity)) return@withTransaction false
        replaceProjectsLocked(projects)
        true
    }

    override suspend fun replaceAgentsOwnedBy(
        identity: NodeIdentity,
        agents: List<NodeAgent>,
    ): Boolean = db.withTransaction {
        if (!owns(identity)) return@withTransaction false
        replaceAgentsLocked(agents)
        true
    }

    /** Low-level atomic replacement for callers that already checked pairing ownership. */
    suspend fun replaceProjects(projects: List<ProjectInfo>) {
        db.withTransaction { replaceProjectsLocked(projects) }
    }

    /** Low-level atomic replacement for callers that already checked pairing ownership. */
    suspend fun replaceAgents(agents: List<NodeAgent>) {
        db.withTransaction { replaceAgentsLocked(agents) }
    }

    private suspend fun replaceProjectsLocked(projects: List<ProjectInfo>) {
        val now = clock()
        projectDao.deleteAll()
        projectDao.upsertAll(
            projects.filter { it.id.isNotBlank() }.map {
                ProjectEntity(id = it.id, name = it.name, updatedAt = now)
            },
        )
    }

    private suspend fun replaceAgentsLocked(agents: List<NodeAgent>) {
        val now = clock()
        profileDao.deleteAll()
        profileDao.upsertAll(agents.filter { it.id.isNotBlank() }.map { it.toEntity(now) })
    }

    suspend fun getProjects(): List<ProjectInfo> =
        RemoteNodeCachePolicy.visible(getPaired(), projectDao.getAll().map {
            ProjectInfo(id = it.id, name = it.name)
        })

    suspend fun getAgents(): List<NodeAgent> =
        RemoteNodeCachePolicy.visible(getPaired(), profileDao.getAll().map { it.toModel() })

    /** Atomically replaces read-only projects/agents only while [identity] still owns the pairing. */
    override suspend fun replaceRemoteDataOwnedBy(
        identity: NodeIdentity,
        projects: List<ProjectInfo>,
        agents: List<NodeAgent>,
    ): Boolean = db.withTransaction {
        if (!owns(identity)) return@withTransaction false
        // Polling must not rewrite identical read-only rows or emit needless Room invalidations.
        val currentProjects = projectDao.getAll().map { it.id to it.name }
        val nextProjects = projects.filter { it.id.isNotBlank() }.map { it.id to it.name }
        if (currentProjects != nextProjects) replaceProjectsLocked(projects)
        val currentAgents = profileDao.getAll().map { it.toModel().copy(modelId = "") }
        val nextAgents = agents.filter { it.id.isNotBlank() }.map { it.copy(modelId = "") }
        if (currentAgents != nextAgents) replaceAgentsLocked(agents)
        true
    }

    suspend fun clearNodeCachesOwnedBy(identity: NodeIdentity): Boolean = db.withTransaction {
        if (!owns(identity)) return@withTransaction false
        clearNodeCachesInternal()
        true
    }

    private suspend fun owns(identity: NodeIdentity): Boolean =
        RemoteNodeCachePolicy.ownsCache(getPaired(), identity.nodeId, identity.deviceId)

    override suspend fun requestIdForKey(key: String, kind: String): String =
        idempotency.requestIdForKey(key, kind)

    private fun PairedNodeEntity.toModel(nodeId: String): PairedNode? {
        if (nodeId.isBlank()) return null
        return PairedNode(
            nodeId = nodeId,
            origin = origin,
            nodeName = nodeName,
            deviceId = deviceId,
            token = token,
            pairedAt = pairedAt,
        )
    }

    /**
     * Existing profile_cache columns are reused for static read-only agents without a schema change:
     * slug=provider, intendedUse=description, prompt=modelName. modelId is live/network-only.
     */
    private fun NodeAgent.toEntity(now: Long) = ProfileEntity(
        id = id,
        slug = provider,
        name = name,
        intendedUse = description,
        prompt = modelName,
        modelAlias = modelAlias,
        effort = effort,
        revision = revision,
        archived = false,
        updatedAt = now,
    )

    private fun ProfileEntity.toModel() = NodeAgent(
        id = id,
        name = name,
        description = intendedUse,
        provider = slug,
        modelAlias = modelAlias,
        modelName = prompt,
        modelId = "",
        effort = effort,
        revision = revision,
    )

    companion object {
        private const val KEY_NODE_ID = "paired_node_id"
        private const val KEY_TRACKED_ACTIVE_WORKERS = "tracked_active_workers"
    }
}
