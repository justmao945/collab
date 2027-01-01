package app.collab.db

import androidx.room.Entity
import androidx.room.Fts4
import androidx.room.FtsOptions
import androidx.room.Index
import androidx.room.PrimaryKey

/** Durable phone-local Director memory row; [scope] is "" for global or a project id. */
@Entity(
    tableName = "memory",
    indices = [
        Index(value = ["scope", "key"], unique = true),
        Index("scope"),
    ],
)
data class MemoryEntity(
    @PrimaryKey(autoGenerate = true) val id: Long = 0,
    val scope: String,
    val key: String,
    val value: String,
    val kind: String,
    val importance: Int,
    val confidence: Double,
    val source: String,
    val sourceWorkerId: String,
    val tags: String,
    val createdAt: Long,
    val updatedAt: Long,
    val lastUsedAt: Long,
    val useCount: Int,
    val fingerprint: String,
    val searchTokens: String,
)

/**
 * External-content FTS table over [MemoryEntity]. Room 2.6.1 has no `@Fts5` annotation
 * (only Fts3/Fts4 in room-common), so this uses the supported external-content FTS4 entity
 * with the unicode61 tokenizer over pre-tokenized [searchTokens] (system ICU WordSegmenter).
 */
@Entity(tableName = "memory_fts")
@Fts4(contentEntity = MemoryEntity::class, tokenizer = FtsOptions.TOKENIZER_UNICODE61)
data class MemoryFtsEntity(
    val key: String,
    val value: String,
    val tags: String,
    val searchTokens: String,
)

