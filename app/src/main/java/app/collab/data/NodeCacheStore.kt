package app.collab.data

import app.collab.db.CatalogDao
import app.collab.db.CollabDatabase
import app.collab.db.IdempotencyDao
import app.collab.db.IdempotencyEntity
import app.collab.db.PairedNodeDao
import app.collab.db.ProfileDao
import app.collab.db.ProjectDao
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
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.builtins.MapSerializer
import kotlinx.serialization.builtins.serializer

/** Narrow pairing credential surface so rescan/pair rules are testable without Room. */
interface PairingStore {
    suspend fun listPaired(): List<PairedNode>

    suspend fun getPaired(nodeId: String): PairedNode?

    suspend fun savePaired(node: PairedNode)

    suspend fun removePaired(nodeId: String)
}

/** Narrow sync cache surface consumed by the polling controller; trivially fakeable on JVM. */
interface NodeSyncCache : PairingStore {
    val catalog: NodeCatalogStore

    suspend fun replaceRemoteDataOwnedBy(
        identity: NodeIdentity,
        projects: List<ProjectInfo>,
        agents: List<NodeAgent>,
    ): Boolean
}

/** Narrow Agent Node data surface consumed by Director tools; trivially fakeable on JVM. */
interface NodeDataStore : WorkerActivityTracker {
    suspend fun listPaired(): List<PairedNode>

    suspend fun getPaired(nodeId: String): PairedNode?

    val catalog: NodeCatalogStore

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

/** JSON codec for the settings-backed pairing list. */
internal object PairedNodesJson {
    private val serializer = ListSerializer(PairedNode.serializer())

    fun encode(nodes: List<PairedNode>): String =
        NodeJson.encodeToString(serializer, nodes)

    fun decode(raw: String): List<PairedNode> = runCatching {
        NodeJson.decodeFromString(serializer, raw)
    }.getOrDefault(emptyList())
}

/**
 * Encrypted pairing credentials and settings-backed metadata. Room v7 schema is unchanged:
 * pairings live as a JSON list in the existing settings KV table, active worker tracking as a JSON
 * map keyed by nodeId+deviceId, and projects/agents only in memory (NodeCatalogStore). Legacy
 * paired_node/project_cache/profile_cache rows are cleared at startup with no migration.
 */
class NodeCacheStore(
    private val db: CollabDatabase,
    private val clock: () -> Long = System::currentTimeMillis,
    override val catalog: NodeCatalogStore = NodeCatalogStore(),
) : NodeDataStore, PairingStore, NodeSyncCache {
    private val idempotency = IdempotencyStore(db.idempotencyDao(), clock)
    private val pairedDao: PairedNodeDao = db.pairedNodeDao()
    private val settingsDao: SettingsDao = db.settingsDao()
    private val catalogDao: CatalogDao = db.catalogDao()
    private val profileDao: ProfileDao = db.profileDao()
    private val workerDao: WorkerDao = db.workerDao()
    private val projectDao: ProjectDao = db.projectDao()
    private val syncStateDao: SyncStateDao = db.syncStateDao()
    private val pairingMutex = Mutex()

    fun observePairedNodes(): Flow<List<PairedNode>> =
        settingsDao.observeAll().map(::pairedListFromSettings)

    /** Single-node compatibility view: first paired node in stable order. */
    fun observePaired(): Flow<PairedNode?> =
        observePairedNodes().map { it.firstOrNull() }

    fun observeProjects(): Flow<List<ProjectInfo>> = catalog.observeProjects()

    fun observeAgents(): Flow<List<NodeAgent>> = catalog.observeAgents()

    override suspend fun listPaired(): List<PairedNode> = readPaired()

    override suspend fun getPaired(nodeId: String): PairedNode? {
        val id = nodeId.trim()
        if (id.isEmpty()) return null
        return readPaired().firstOrNull { it.nodeId == id }
    }

    override suspend fun savePaired(node: PairedNode) {
        require(node.nodeId.isNotBlank()) { "nodeId is required" }
        pairingMutex.withLock {
            val current = readPairedLocked()
            val existing = current.firstOrNull { it.nodeId == node.nodeId }
            val next = if (existing == null) {
                current + node
            } else {
                current.map { if (it.nodeId == node.nodeId) node else it }
            }
            writePairedLocked(next)
            if (existing != null && existing.deviceId != node.deviceId) {
                clearTrackedForNode(node.nodeId)
                catalog.clear(node.nodeId)
            }
        }
    }

    override suspend fun removePaired(nodeId: String) {
        val id = nodeId.trim()
        pairingMutex.withLock {
            val current = readPairedLocked()
            val next = current.filterNot { it.nodeId == id }
            if (next.size != current.size) writePairedLocked(next)
        }
        clearTrackedForNode(id)
        catalog.clear(id)
    }

    private fun pairedListFromSettings(settings: List<SettingEntity>): List<PairedNode> {
        val raw = settings.firstOrNull { it.key == KEY_PAIRED_NODES }?.value ?: return emptyList()
        return PairedNodesJson.decode(raw)
    }

    private suspend fun readPaired(): List<PairedNode> =
        settingsDao.get(KEY_PAIRED_NODES)?.let(PairedNodesJson::decode) ?: emptyList()

    private suspend fun readPairedLocked(): List<PairedNode> = readPaired()

    private suspend fun writePairedLocked(nodes: List<PairedNode>) {
        if (nodes.isEmpty()) {
            settingsDao.delete(KEY_PAIRED_NODES)
        } else {
            settingsDao.put(SettingEntity(KEY_PAIRED_NODES, PairedNodesJson.encode(nodes)))
        }
    }

    override suspend fun getTrackedActiveWorkers(nodeId: String, deviceId: String): TrackedActiveWorkers? {
        val key = trackedActiveKey(nodeId, deviceId)
        return readTrackedMap()[key]?.takeIf { it.nodeId == nodeId.trim() && it.deviceId == deviceId }
    }

    override suspend fun listTrackedActiveWorkers(): List<TrackedActiveWorkers> =
        readTrackedMap().values.toList()

    override suspend fun setTrackedActiveWorkers(value: TrackedActiveWorkers?) {
        trackerWriteMutex.withLock {
            if (value == null) {
                writeTrackedMap(emptyMap())
            } else {
                val key = trackedActiveKey(value.nodeId, value.deviceId)
                writeTrackedMap(readTrackedMap() + (key to value.copy(nodeId = value.nodeId.trim())))
            }
        }
    }

    override suspend fun clearAllTrackedActiveWorkers() {
        trackerWriteMutex.withLock { writeTrackedMap(emptyMap()) }
    }

    override suspend fun clearTrackedActiveWorkers(nodeId: String, deviceId: String) {
        val key = trackedActiveKey(nodeId, deviceId)
        trackerWriteMutex.withLock {
            val current = readTrackedMap()
            if (current.containsKey(key)) writeTrackedMap(current - key)
        }
    }

    private suspend fun clearTrackedForNode(nodeId: String) {
        val id = nodeId.trim()
        if (id.isEmpty()) return
        trackerWriteMutex.withLock {
            val current = readTrackedMap()
            val next = current.filterValues { it.nodeId != id }
            if (next.size != current.size) writeTrackedMap(next)
        }
    }

    override suspend fun updateTrackedActiveWorkers(
        paired: PairedNode,
        transform: (Set<String>) -> Set<String>,
    ): TrackedActiveWorkers? = trackerWriteMutex.withLock {
        if (!RemoteNodeCachePolicy.ownsCache(getPaired(paired.nodeId), paired.nodeId, paired.deviceId)) {
            return@withLock null
        }
        val identity = RemoteNodeCachePolicy.identity(paired)
        val key = trackedActiveKey(identity.nodeId, identity.deviceId)
        val current = readTrackedMap()
        val existing = current[key]
            ?.takeIf { it.nodeId == identity.nodeId && it.deviceId == identity.deviceId }
            ?.workerIds
            .orEmpty()
        val next = TrackedActiveWorkers(
            nodeId = identity.nodeId,
            deviceId = identity.deviceId,
            workerIds = transform(existing),
        )
        writeTrackedMap(current + (key to next))
        next
    }

    private suspend fun readTrackedMap(): Map<String, TrackedActiveWorkers> {
        val raw = settingsDao.get(KEY_TRACKED_ACTIVE_WORKERS_BY_NODE) ?: return emptyMap()
        return runCatching {
            NodeJson.decodeFromString(trackedMapSerializer, raw)
        }.getOrDefault(emptyMap())
    }

    private suspend fun writeTrackedMap(map: Map<String, TrackedActiveWorkers>) {
        if (map.isEmpty()) {
            settingsDao.delete(KEY_TRACKED_ACTIVE_WORKERS_BY_NODE)
        } else {
            settingsDao.put(
                SettingEntity(
                    KEY_TRACKED_ACTIVE_WORKERS_BY_NODE,
                    NodeJson.encodeToString(trackedMapSerializer, map),
                ),
            )
        }
    }

    /** Startup cleanup: legacy remote rows and single-pairing metadata; local chat stays intact. */
    suspend fun clearLegacyRemoteCaches() {
        db.withTransaction {
            pairedDao.deleteAll()
            catalogDao.deleteAll()
            profileDao.deleteAll()
            workerDao.deleteAll()
            projectDao.deleteAll()
            syncStateDao.deleteAll()
        }
        settingsDao.delete(KEY_LEGACY_NODE_ID)
        settingsDao.delete(KEY_LEGACY_TRACKED_ACTIVE_WORKERS)
    }

    override suspend fun replaceProjectsOwnedBy(
        identity: NodeIdentity,
        projects: List<ProjectInfo>,
    ): Boolean {
        if (!owns(identity)) return false
        catalog.replaceProjects(identity.nodeId, projects)
        return true
    }

    override suspend fun replaceAgentsOwnedBy(
        identity: NodeIdentity,
        agents: List<NodeAgent>,
    ): Boolean {
        if (!owns(identity)) return false
        catalog.replaceAgents(identity.nodeId, agents)
        return true
    }

    override suspend fun replaceRemoteDataOwnedBy(
        identity: NodeIdentity,
        projects: List<ProjectInfo>,
        agents: List<NodeAgent>,
    ): Boolean {
        if (!owns(identity)) return false
        catalog.replace(identity.nodeId, projects, agents)
        return true
    }

    private suspend fun owns(identity: NodeIdentity): Boolean =
        RemoteNodeCachePolicy.ownsCache(getPaired(identity.nodeId), identity.nodeId, identity.deviceId)

    override suspend fun requestIdForKey(key: String, kind: String): String =
        idempotency.requestIdForKey(key, kind)

    companion object {
        private const val KEY_PAIRED_NODES = "paired_nodes"
        private const val KEY_TRACKED_ACTIVE_WORKERS_BY_NODE = "tracked_active_workers_by_node"
        private const val KEY_LEGACY_NODE_ID = "paired_node_id"
        private const val KEY_LEGACY_TRACKED_ACTIVE_WORKERS = "tracked_active_workers"
        private val trackedMapSerializer = MapSerializer(
            String.serializer(),
            TrackedActiveWorkers.serializer(),
        )
    }
}
