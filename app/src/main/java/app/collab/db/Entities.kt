package app.collab.db

import androidx.room.ColumnInfo
import androidx.room.Entity
import androidx.room.Index
import androidx.room.PrimaryKey

@Entity(tableName = "timeline_messages", indices = [Index("createdAt")])
data class TimelineMessageEntity(
    @PrimaryKey val id: String,
    val role: String, // user | assistant | task | event
    val content: String,
    val createdAt: Long,
    val status: String = "complete", // complete | error | error_no_key | stopped | streaming
    val kind: String = "chat", // chat | task | worker_event
    val refId: String? = null,
    val title: String? = null,
    val reasoning: String? = null,
    val replyMetrics: String? = null,
)

@Entity(tableName = "context_checkpoint")
data class ContextCheckpointEntity(
    @PrimaryKey val id: Int = 1,
    val messagesJson: String = "[]",
    val digest: String? = null,
    val lastPromptTokens: Long = 0,
    val updatedAt: Long = 0,
)

@Entity(tableName = "context_events", indices = [Index(value = ["localId"], unique = true)])
data class ContextEventEntity(
    @PrimaryKey(autoGenerate = true) val seq: Long = 0,
    val localId: String? = null,
    val messageJson: String,
    val createdAt: Long,
)

@Entity(tableName = "todos")
data class TodoEntity(
    @PrimaryKey val id: String,
    val text: String,
    val done: Boolean = false,
    val createdAt: Long,
    val updatedAt: Long,
)

@Entity(tableName = "documents")
data class DocumentEntity(
    @PrimaryKey val id: String,
    val title: String,
    val content: String,
    val version: Int,
    val createdAt: Long,
    val updatedAt: Long,
)

data class DocumentSummary(
    val id: String,
    val title: String,
    val version: Int,
    val createdAt: Long,
    val updatedAt: Long,
)

@Entity(tableName = "document_versions", primaryKeys = ["documentId", "version"])
data class DocumentVersionEntity(
    val documentId: String,
    val version: Int,
    val title: String,
    val content: String,
    val createdAt: Long,
)

@Entity(tableName = "paired_node")
data class PairedNodeEntity(
    @PrimaryKey val id: Int = 1,
    val origin: String,
    val nodeName: String,
    val deviceId: String,
    val token: String,
    val pairedAt: Long,
)

@Entity(tableName = "model_catalog")
data class ModelEntity(
    @PrimaryKey val alias: String,
    val name: String,
    val provider: String,
    val modelId: String,
    val effortsJson: String,
    val defaultEffort: String?,
    val updatedAt: Long,
)

@Entity(tableName = "profile_cache")
data class ProfileEntity(
    @PrimaryKey val id: String,
    val slug: String,
    val name: String,
    val intendedUse: String,
    val prompt: String,
    val modelAlias: String,
    val effort: String,
    val revision: Int,
    val archived: Boolean,
    val updatedAt: Long,
)

@Entity(tableName = "worker_cache", indices = [Index("createdAt"), Index("listOrdinal")])
data class WorkerEntity(
    @PrimaryKey val id: String,
    val projectId: String,
    val profileId: String,
    val profileRevision: Int,
    val name: String,
    val modelAlias: String,
    val modelName: String,
    val effort: String,
    val brief: String,
    val status: String,
    val currentActivity: String,
    val turn: Int,
    val createdAt: Long,
    val updatedAt: Long,
    val result: String?,
    val error: String?,
    val changedPathsJson: String,
    val testEvidenceJson: String,
    @ColumnInfo(defaultValue = "0") val listOrdinal: Int = 0,
    val contextWindow: Int = 0,
    val startedAt: Long = 0,
    val finishedAt: Long = 0,
    val usageJson: String = "{}",
)

@Entity(tableName = "project_cache")
data class ProjectEntity(
    @PrimaryKey val id: String,
    val name: String,
    val updatedAt: Long,
)

@Entity(tableName = "sync_state")
data class SyncStateEntity(
    @PrimaryKey val id: Int = 1,
    val epoch: String? = null,
    val lastSeq: Long = 0,
    val headSeq: Long = 0,
    val updatedAt: Long = 0,
)

@Entity(tableName = "settings")
data class SettingEntity(
    @PrimaryKey val key: String,
    val value: String,
)

@Entity(tableName = "pending_prompts", indices = [Index("createdAt")])
data class PendingPromptEntity(
    @PrimaryKey val id: String,
    val text: String,
    val createdAt: Long,
    val status: String, // pending | running | done | cancelled
)

@Entity(tableName = "idempotency_records")
data class IdempotencyEntity(
    @PrimaryKey val key: String,
    val requestId: String,
    val kind: String,
    val createdAt: Long,
)

@Entity(tableName = "director_triggers")
data class DirectorTriggerEntity(
    @PrimaryKey val key: String,
    val workerId: String,
    val payloadJson: String,
    val createdAt: Long,
    val consumedAt: Long? = null,
)
