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
        PairedServerEntity::class,
        ModelEntity::class,
        ProfileEntity::class,
        WorkerEntity::class,
        ProjectEntity::class,
        SyncStateEntity::class,
        SettingEntity::class,
        PendingPromptEntity::class,
        IdempotencyEntity::class,
        DirectorTriggerEntity::class,
    ],
    version = 2,
    exportSchema = true,
)
abstract class CollabDatabase : RoomDatabase() {
    abstract fun timelineDao(): TimelineDao
    abstract fun contextDao(): ContextDao
    abstract fun todoDao(): TodoDao
    abstract fun documentDao(): DocumentDao
    abstract fun pairedServerDao(): PairedServerDao
    abstract fun catalogDao(): CatalogDao
    abstract fun profileDao(): ProfileDao
    abstract fun workerDao(): WorkerDao
    abstract fun projectDao(): ProjectDao
    abstract fun syncStateDao(): SyncStateDao
    abstract fun settingsDao(): SettingsDao
    abstract fun pendingPromptDao(): PendingPromptDao
    abstract fun idempotencyDao(): IdempotencyDao
    abstract fun triggerDao(): DirectorTriggerDao
}

object CollabMigrations {
    /** Versioned migration entry point. All future schema changes must add an explicit migration. */
    val MIGRATION_1_2: Migration = object : Migration(1, 2) {
        override fun migrate(db: SupportSQLiteDatabase) {
            // Persistent creation/list order: never order workers by lossy millisecond timestamps.
            db.execSQL("ALTER TABLE worker_cache ADD COLUMN listOrdinal INTEGER NOT NULL DEFAULT 0")
            db.execSQL("CREATE INDEX IF NOT EXISTS index_worker_cache_listOrdinal ON worker_cache(listOrdinal)")
        }
    }

    val ALL: Array<Migration> = arrayOf(MIGRATION_1_2)
}

object CollabDatabaseFactory {
    const val DB_NAME = "collab.db"

    @Volatile
    private var sqlCipherLoaded = false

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
            .addMigrations(*CollabMigrations.ALL)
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
