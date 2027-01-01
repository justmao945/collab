package app.collab.db

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import androidx.room.Transaction
import kotlinx.coroutines.flow.Flow

@Dao
interface MemoryDao {
    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsert(entity: MemoryEntity): Long

    @Query("DELETE FROM memory WHERE scope = :scope AND `key` = :key")
    suspend fun deleteByScopeKey(scope: String, key: String): Int

    @Query("SELECT * FROM memory WHERE scope = :scope AND `key` = :key LIMIT 1")
    suspend fun getByScopeKey(scope: String, key: String): MemoryEntity?

    @Query("SELECT * FROM memory WHERE scope = :scope ORDER BY updatedAt ASC, `key` ASC")
    fun listByScope(scope: String): Flow<List<MemoryEntity>>

    @Query("SELECT * FROM memory WHERE scope = :scope ORDER BY updatedAt ASC, `key` ASC")
    suspend fun getByScope(scope: String): List<MemoryEntity>

    @Query("SELECT * FROM memory ORDER BY scope ASC, updatedAt ASC, `key` ASC")
    suspend fun getAll(): List<MemoryEntity>

    @Query("SELECT * FROM memory")
    fun observeAll(): Flow<List<MemoryEntity>>

    @Query("SELECT COUNT(*) FROM memory")
    suspend fun count(): Int

    @Query(
        "SELECT * FROM memory WHERE scope IN ('', :projectId) " +
            "ORDER BY importance DESC, MAX(updatedAt, lastUsedAt) DESC, updatedAt DESC, `key` ASC " +
            "LIMIT :limit",
    )
    suspend fun candidates(projectId: String, limit: Int): List<MemoryEntity>

    @Query(
        "SELECT m.* FROM memory m JOIN memory_fts ON memory_fts.rowid = m.id " +
            "WHERE memory_fts MATCH :matchQuery AND m.scope IN ('', :projectId) " +
            "ORDER BY m.importance DESC, MAX(m.updatedAt, m.lastUsedAt) DESC, m.updatedAt DESC, m.`key` ASC " +
            "LIMIT :limit",
    )
    suspend fun search(matchQuery: String, projectId: String, limit: Int): List<MemoryEntity>

    @Query("UPDATE memory SET useCount = useCount + 1, lastUsedAt = :now WHERE id IN (:ids)")
    suspend fun touchUsed(ids: List<Long>, now: Long)

    @Query("DELETE FROM memory")
    suspend fun clearAll()

    @Query(
        "SELECT * FROM memory WHERE scope = :scope " +
            "ORDER BY importance DESC, updatedAt DESC, `key` ASC LIMIT :limit OFFSET :offset",
    )
    suspend fun pageInScope(scope: String, limit: Int, offset: Int): List<MemoryEntity>

    /** Atomically upserts the merged target and deletes only the given source keys in one scope. */
    @Transaction
    suspend fun applyScopedMerge(target: MemoryEntity, scope: String, deleteKeys: List<String>) {
        upsert(target)
        for (key in deleteKeys) {
            if (key != target.key) deleteByScopeKey(scope, key)
        }
    }
}
