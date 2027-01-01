package app.collab.db

import android.content.Context
import androidx.room.Database
import androidx.room.Room
import androidx.room.RoomDatabase
import androidx.room.migration.Migration
import androidx.room.withTransaction
import androidx.sqlite.db.SupportSQLiteDatabase
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import net.zetetic.database.sqlcipher.SupportOpenHelperFactory

@Database(
    entities = [
        TimelineMessageEntity::class,
        ContextCheckpointEntity::class,
        ContextEventEntity::class,
        TodoEntity::class,
        DocumentEntity::class,
        DocumentVersionEntity::class,
        PairedNodeEntity::class,
        ModelEntity::class,
        ProfileEntity::class,
        WorkerEntity::class,
        ProjectEntity::class,
        SyncStateEntity::class,
        SettingEntity::class,
        PendingPromptEntity::class,
        IdempotencyEntity::class,
        DirectorTriggerEntity::class,
        MemoryEntity::class,
        MemoryFtsEntity::class,
    ],
    version = 9,
    exportSchema = true,
)
abstract class CollabDatabase : RoomDatabase() {
    abstract fun timelineDao(): TimelineDao
    abstract fun contextDao(): ContextDao
    abstract fun todoDao(): TodoDao
    abstract fun documentDao(): DocumentDao
    abstract fun pairedNodeDao(): PairedNodeDao
    abstract fun catalogDao(): CatalogDao
    abstract fun profileDao(): ProfileDao
    abstract fun workerDao(): WorkerDao
    abstract fun projectDao(): ProjectDao
    abstract fun syncStateDao(): SyncStateDao
    abstract fun settingsDao(): SettingsDao
    abstract fun pendingPromptDao(): PendingPromptDao
    abstract fun idempotencyDao(): IdempotencyDao
    abstract fun triggerDao(): DirectorTriggerDao
    abstract fun memoryDao(): MemoryDao
}

/** Adds the nullable assistant reply metrics JSON column without touching existing rows. */
val MIGRATION_8_9: Migration = object : Migration(8, 9) {
    override fun migrate(db: SupportSQLiteDatabase) {
        db.execSQL("ALTER TABLE timeline_messages ADD COLUMN replyMetrics TEXT")
    }
}

object CollabDatabaseFactory {
    const val DB_NAME = "collab.db"

    @Volatile
    private var sqlCipherLoaded = false

    /**
     * Opens the SQLCipher-encrypted Room database. Every schema version bump ships an explicit
     * Migration; Room refuses to open when a migration path is missing and never drops user data.
     */
    fun open(context: Context, passphrase: ByteArray): CollabDatabase {
        require(passphrase.size == 32) { "SQLCipher passphrase must be 32 bytes" }
        loadSqlCipher()
        // Pass a copy so SQLCipher can clear its own buffer without touching the caller's array.
        val factory = SupportOpenHelperFactory(passphrase.copyOf())
        return Room.databaseBuilder(
            context.applicationContext,
            CollabDatabase::class.java,
            DB_NAME,
        )
            .openHelperFactory(factory)
            .addMigrations(MIGRATION_8_9)
            .build()
    }

    @Synchronized
    private fun loadSqlCipher() {
        if (sqlCipherLoaded) return
        System.loadLibrary("sqlcipher")
        sqlCipherLoaded = true
    }
}

/** Serializes multi-step store mutations inside Room transactions. */
interface TransactionRunner {
    suspend fun <T> run(block: suspend () -> T): T
}

class RoomTransactionRunner(private val database: CollabDatabase) : TransactionRunner {
    private val mutex = Mutex()

    override suspend fun <T> run(block: suspend () -> T): T = mutex.withLock {
        database.withTransaction { block() }
    }
}
