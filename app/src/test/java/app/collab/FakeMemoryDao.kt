package app.collab

import app.collab.db.MemoryDao
import app.collab.db.MemoryEntity
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.map

/** In-memory MemoryDao with FTS-like prefix matching for JVM MemoryStore tests. */
class FakeMemoryDao : MemoryDao {
    private val rows = LinkedHashMap<Long, MemoryEntity>()
    private val flow = MutableStateFlow<List<MemoryEntity>>(emptyList())
    private var nextId = 1L
    var clearAllCalls: Int = 0
        private set

    private fun publish() {
        flow.value = rows.values.sortedWith(compareBy({ it.scope }, { it.updatedAt }, { it.key }))
    }

    override suspend fun upsert(entity: MemoryEntity): Long {
        val existing = if (entity.id > 0L) {
            rows[entity.id]
        } else {
            rows.values.firstOrNull { it.scope == entity.scope && it.key == entity.key }
        }
        val id = existing?.id ?: if (entity.id > 0L) entity.id else nextId++
        nextId = maxOf(nextId, id + 1)
        rows[id] = entity.copy(id = id)
        publish()
        return id
    }

    override suspend fun deleteByScopeKey(scope: String, key: String): Int {
        val target = rows.values.firstOrNull { it.scope == scope && it.key == key } ?: return 0
        rows.remove(target.id)
        publish()
        return 1
    }

    override suspend fun getByScopeKey(scope: String, key: String): MemoryEntity? =
        rows.values.firstOrNull { it.scope == scope && it.key == key }

    override fun listByScope(scope: String): Flow<List<MemoryEntity>> =
        flow.map { list -> list.filter { it.scope == scope }.sortedWith(compareBy({ it.updatedAt }, { it.key })) }

    override suspend fun getByScope(scope: String): List<MemoryEntity> =
        rows.values.filter { it.scope == scope }.sortedWith(compareBy({ it.updatedAt }, { it.key }))

    override suspend fun getAll(): List<MemoryEntity> =
        rows.values.sortedWith(compareBy({ it.scope }, { it.updatedAt }, { it.key }))

    override fun observeAll(): Flow<List<MemoryEntity>> = flow

    override suspend fun count(): Int = rows.size

    override suspend fun candidates(projectId: String, limit: Int): List<MemoryEntity> =
        rows.values.filter { it.scope == "" || it.scope == projectId }
            .sortedWith(
                compareByDescending<MemoryEntity> { it.importance }
                    .thenByDescending { maxOf(it.updatedAt, it.lastUsedAt) }
                    .thenByDescending { it.updatedAt }
                    .thenBy { it.key },
            )
            .take(limit)

    override suspend fun search(matchQuery: String, projectId: String, limit: Int): List<MemoryEntity> {
        val terms = matchQuery.split(" OR ").mapNotNull { raw ->
            val trimmed = raw.trim().removeSuffix("*").trim()
            when {
                trimmed.startsWith("\"") && trimmed.endsWith("\"") ->
                    trimmed.substring(1, trimmed.length - 1).replace("\"\"", "\"")
                trimmed.isEmpty() -> null
                else -> trimmed
            }
        }
        if (terms.isEmpty()) return emptyList()
        return rows.values.filter { entity ->
            (entity.scope == "" || entity.scope == projectId) &&
                terms.any { term ->
                    entity.searchTokens.split(' ').any { token -> token.startsWith(term) }
                }
        }.sortedWith(
            compareByDescending<MemoryEntity> { it.importance }
                .thenByDescending { maxOf(it.updatedAt, it.lastUsedAt) }
                .thenByDescending { it.updatedAt }
                .thenBy { it.key },
        ).take(limit)
    }

    override suspend fun touchUsed(ids: List<Long>, now: Long) {
        for (id in ids) {
            val row = rows[id] ?: continue
            rows[id] = row.copy(useCount = row.useCount + 1, lastUsedAt = now)
        }
        publish()
    }

    override suspend fun pageInScope(scope: String, limit: Int, offset: Int): List<MemoryEntity> =
        rows.values.filter { it.scope == scope }
            .sortedWith(
                compareByDescending<MemoryEntity> { it.importance }
                    .thenByDescending { it.updatedAt }
                    .thenBy { it.key },
            )
            .drop(offset)
            .take(limit)

    override suspend fun clearAll() {
        clearAllCalls++
        rows.clear()
        publish()
    }
}
