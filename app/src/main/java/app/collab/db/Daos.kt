package app.collab.db

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.PrimaryKey
import androidx.room.Query
import kotlinx.coroutines.flow.Flow

@Dao
interface TimelineDao {
    @Query("SELECT * FROM timeline_messages ORDER BY createdAt ASC, id ASC")
    fun observeAll(): Flow<List<TimelineMessageEntity>>

    @Query("SELECT * FROM timeline_messages WHERE id = :id")
    suspend fun getById(id: String): TimelineMessageEntity?

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsert(message: TimelineMessageEntity)

    @Query("DELETE FROM timeline_messages WHERE id = :id")
    suspend fun deleteById(id: String)

    @Query("DELETE FROM timeline_messages")
    suspend fun deleteAll()
}

@Dao
interface ContextDao {
    @Query("SELECT * FROM context_checkpoint WHERE id = 1")
    suspend fun getCheckpoint(): ContextCheckpointEntity?

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun putCheckpoint(checkpoint: ContextCheckpointEntity)

    @Query("SELECT * FROM context_events ORDER BY seq ASC")
    suspend fun getEvents(): List<ContextEventEntity>

    @Insert(onConflict = OnConflictStrategy.IGNORE)
    suspend fun insertEvent(event: ContextEventEntity): Long

    @Query("DELETE FROM context_events WHERE seq <= :seq")
    suspend fun deleteEventsUpTo(seq: Long)

    @Query("DELETE FROM context_events")
    suspend fun deleteAllEvents()
}

@Dao
interface TodoDao {
    @Query("SELECT * FROM todos ORDER BY createdAt ASC, id ASC")
    fun observeAll(): Flow<List<TodoEntity>>

    @Query("SELECT * FROM todos ORDER BY createdAt ASC, id ASC")
    suspend fun getAll(): List<TodoEntity>

    @Query("SELECT * FROM todos WHERE id = :id")
    suspend fun getById(id: String): TodoEntity?

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsert(todo: TodoEntity)

    @Query("DELETE FROM todos WHERE id = :id")
    suspend fun deleteById(id: String): Int
}

@Dao
interface DocumentDao {
    @Query("SELECT id, title, version, createdAt, updatedAt FROM documents ORDER BY updatedAt DESC, id ASC")
    fun observeSummaries(): Flow<List<DocumentSummary>>

    @Query("SELECT id, title, version, createdAt, updatedAt FROM documents ORDER BY updatedAt DESC, id ASC")
    suspend fun getSummaries(): List<DocumentSummary>

    @Query("SELECT * FROM documents ORDER BY updatedAt DESC, id ASC")
    suspend fun getAll(): List<DocumentEntity>

    @Query("SELECT * FROM documents ORDER BY updatedAt DESC, id ASC")
    fun observeAll(): Flow<List<DocumentEntity>>

    @Query("SELECT * FROM documents WHERE id = :id")
    suspend fun getById(id: String): DocumentEntity?

    @Insert(onConflict = OnConflictStrategy.ABORT)
    suspend fun insert(document: DocumentEntity)

    @Query(
        "UPDATE documents SET title = :title, content = :content, version = :newVersion, updatedAt = :updatedAt " +
            "WHERE id = :id AND version = :expectedVersion",
    )
    suspend fun updateIfVersion(
        id: String,
        title: String,
        content: String,
        newVersion: Int,
        expectedVersion: Int,
        updatedAt: Long,
    ): Int

    @Query("DELETE FROM documents WHERE id = :id")
    suspend fun deleteById(id: String): Int

    @Insert(onConflict = OnConflictStrategy.ABORT)
    suspend fun insertVersion(version: DocumentVersionEntity)

    @Query("SELECT * FROM document_versions WHERE documentId = :documentId ORDER BY version DESC")
    suspend fun getVersions(documentId: String): List<DocumentVersionEntity>

    @Query("DELETE FROM document_versions WHERE documentId = :documentId")
    suspend fun deleteVersions(documentId: String)
}

@Dao
interface PairedServerDao {
    @Query("SELECT * FROM paired_server WHERE id = 1")
    fun observe(): Flow<PairedServerEntity?>

    @Query("SELECT * FROM paired_server WHERE id = 1")
    suspend fun get(): PairedServerEntity?

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun put(server: PairedServerEntity)

    @Query("DELETE FROM paired_server")
    suspend fun deleteAll()
}

@Dao
interface CatalogDao {
    @Query("SELECT * FROM model_catalog ORDER BY name ASC, alias ASC")
    fun observeAll(): Flow<List<ModelEntity>>

    @Query("SELECT * FROM model_catalog ORDER BY name ASC, alias ASC")
    suspend fun getAll(): List<ModelEntity>

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insertAll(models: List<ModelEntity>)

    @Query("DELETE FROM model_catalog")
    suspend fun deleteAll()
}

@Dao
interface ProfileDao {
    @Query("SELECT * FROM profile_cache ORDER BY name ASC, id ASC")
    fun observeAll(): Flow<List<ProfileEntity>>

    @Query("SELECT * FROM profile_cache ORDER BY name ASC, id ASC")
    suspend fun getAll(): List<ProfileEntity>

    @Query("SELECT * FROM profile_cache WHERE id = :id")
    suspend fun getById(id: String): ProfileEntity?

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsert(profile: ProfileEntity)

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsertAll(profiles: List<ProfileEntity>)

    @Query("DELETE FROM profile_cache")
    suspend fun deleteAll()
}

@Dao
interface WorkerDao {
    @Query("SELECT * FROM worker_cache ORDER BY listOrdinal ASC, id ASC")
    fun observeAll(): Flow<List<WorkerEntity>>

    @Query("SELECT * FROM worker_cache ORDER BY listOrdinal ASC, id ASC")
    suspend fun getAll(): List<WorkerEntity>

    @Query("SELECT * FROM worker_cache WHERE id = :id")
    suspend fun getById(id: String): WorkerEntity?

    @Query("SELECT MAX(listOrdinal) FROM worker_cache")
    suspend fun maxOrdinal(): Int?

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsert(worker: WorkerEntity)

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsertAll(workers: List<WorkerEntity>)

    @Query("DELETE FROM worker_cache")
    suspend fun deleteAll()

    @Query("SELECT COUNT(*) FROM worker_cache WHERE status IN ('queued', 'running')")
    fun observeActiveCount(): Flow<Int>
}

@Dao
interface ProjectDao {
    @Query("SELECT * FROM project_cache ORDER BY name ASC, id ASC")
    fun observeAll(): Flow<List<ProjectEntity>>

    @Query("SELECT * FROM project_cache ORDER BY name ASC, id ASC")
    suspend fun getAll(): List<ProjectEntity>

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsertAll(projects: List<ProjectEntity>)

    @Query("DELETE FROM project_cache")
    suspend fun deleteAll()
}

@Dao
interface SyncStateDao {
    @Query("SELECT * FROM sync_state WHERE id = 1")
    fun observe(): Flow<SyncStateEntity?>

    @Query("SELECT * FROM sync_state WHERE id = 1")
    suspend fun get(): SyncStateEntity?

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun put(state: SyncStateEntity)

    @Query("DELETE FROM sync_state")
    suspend fun deleteAll()
}

@Dao
interface SettingsDao {
    @Query("SELECT * FROM settings")
    fun observeAll(): Flow<List<SettingEntity>>

    @Query("SELECT value FROM settings WHERE `key` = :key")
    suspend fun get(key: String): String?

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun put(setting: SettingEntity)

    @Query("DELETE FROM settings WHERE `key` = :key")
    suspend fun delete(key: String)
}

@Dao
interface PendingPromptDao {
    @Query("SELECT * FROM pending_prompts ORDER BY createdAt ASC, id ASC")
    suspend fun getAll(): List<PendingPromptEntity>

    @Query("SELECT * FROM pending_prompts WHERE id = :id")
    suspend fun getById(id: String): PendingPromptEntity?

    @Query("SELECT * FROM pending_prompts WHERE status IN ('pending', 'running') ORDER BY createdAt ASC, id ASC")
    suspend fun getActive(): List<PendingPromptEntity>

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsert(prompt: PendingPromptEntity)

    @Query("UPDATE pending_prompts SET status = :status WHERE id = :id")
    suspend fun updateStatus(id: String, status: String)

    @Query("UPDATE pending_prompts SET status = 'pending' WHERE status = 'running'")
    suspend fun markRunningPending()
}

@Dao
interface IdempotencyDao {
    @Query("SELECT * FROM idempotency_records WHERE `key` = :key")
    suspend fun get(key: String): IdempotencyEntity?

    @Insert(onConflict = OnConflictStrategy.IGNORE)
    suspend fun insert(record: IdempotencyEntity): Long

    @Query("SELECT * FROM idempotency_records WHERE `key` = :key")
    suspend fun getRecord(key: String): IdempotencyEntity?
}

@Dao
interface DirectorTriggerDao {
    @Insert(onConflict = OnConflictStrategy.IGNORE)
    suspend fun insertIgnore(trigger: DirectorTriggerEntity): Long

    @Query("SELECT * FROM director_triggers WHERE `key` = :key")
    suspend fun get(key: String): DirectorTriggerEntity?

    @Query("SELECT * FROM director_triggers WHERE consumedAt IS NULL ORDER BY createdAt ASC")
    suspend fun listUnconsumed(): List<DirectorTriggerEntity>

    @Query("UPDATE director_triggers SET consumedAt = :at WHERE `key` = :key")
    suspend fun markConsumed(key: String, at: Long)

    @Query("SELECT COUNT(*) FROM director_triggers WHERE consumedAt IS NULL")
    fun observeUnconsumedCount(): Flow<Int>
}
