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
    version = 4,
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

    /**
     * Removes the legacy TLS SPKI pin and clears any HTTPS/SPKI pairing so a fresh plaintext HTTP
     * QR pair is required. Local chat, documents, to-dos, settings and cached data are preserved.
     */
    val MIGRATION_2_3: Migration = object : Migration(2, 3) {
        override fun migrate(db: SupportSQLiteDatabase) {
            db.execSQL(
                "INSERT OR REPLACE INTO settings (key, value) " +
                    "SELECT 'pairing_reset_for_http', '1' WHERE EXISTS (SELECT 1 FROM paired_server WHERE id = 1)",
            )
            db.execSQL("DROP TABLE paired_server")
            db.execSQL(
                "CREATE TABLE IF NOT EXISTS `paired_server` (" +
                    "`id` INTEGER NOT NULL, " +
                    "`origin` TEXT NOT NULL, " +
                    "`serverName` TEXT NOT NULL, " +
                    "`deviceId` TEXT NOT NULL, " +
                    "`token` TEXT NOT NULL, " +
                    "`pairedAt` INTEGER NOT NULL, " +
                    "PRIMARY KEY(`id`))",
            )
            db.execSQL("DELETE FROM sync_state")
        }
    }

    /**
     * Child agent profiles no longer carry tool policy or default project fields, and workers run
     * remote omp with its normal tools. Rebuild both cache tables to drop obsolete columns while
     * preserving every cached row. Local chat, documents and to-dos are untouched.
     */
    val MIGRATION_3_4: Migration = object : Migration(3, 4) {
        override fun migrate(db: SupportSQLiteDatabase) {
            db.execSQL(
                "CREATE TABLE IF NOT EXISTS `profile_cache_new` (" +
                    "`id` TEXT NOT NULL, " +
                    "`slug` TEXT NOT NULL, " +
                    "`name` TEXT NOT NULL, " +
                    "`intendedUse` TEXT NOT NULL, " +
                    "`prompt` TEXT NOT NULL, " +
                    "`modelAlias` TEXT NOT NULL, " +
                    "`effort` TEXT NOT NULL, " +
                    "`revision` INTEGER NOT NULL, " +
                    "`archived` INTEGER NOT NULL, " +
                    "`updatedAt` INTEGER NOT NULL, " +
                    "PRIMARY KEY(`id`))",
            )
            db.execSQL(
                "INSERT INTO `profile_cache_new` " +
                    "(`id`, `slug`, `name`, `intendedUse`, `prompt`, `modelAlias`, `effort`, " +
                    "`revision`, `archived`, `updatedAt`) " +
                    "SELECT `id`, `slug`, `name`, `intendedUse`, `prompt`, `modelAlias`, `effort`, " +
                    "`revision`, `archived`, `updatedAt` FROM `profile_cache`",
            )
            db.execSQL("DROP TABLE `profile_cache`")
            db.execSQL("ALTER TABLE `profile_cache_new` RENAME TO `profile_cache`")

            db.execSQL(
                "CREATE TABLE IF NOT EXISTS `worker_cache_new` (" +
                    "`id` TEXT NOT NULL, " +
                    "`projectId` TEXT NOT NULL, " +
                    "`profileId` TEXT NOT NULL, " +
                    "`profileRevision` INTEGER NOT NULL, " +
                    "`name` TEXT NOT NULL, " +
                    "`modelAlias` TEXT NOT NULL, " +
                    "`modelName` TEXT NOT NULL, " +
                    "`effort` TEXT NOT NULL, " +
                    "`brief` TEXT NOT NULL, " +
                    "`status` TEXT NOT NULL, " +
                    "`currentActivity` TEXT NOT NULL, " +
                    "`turn` INTEGER NOT NULL, " +
                    "`createdAt` INTEGER NOT NULL, " +
                    "`updatedAt` INTEGER NOT NULL, " +
                    "`result` TEXT, " +
                    "`error` TEXT, " +
                    "`changedPathsJson` TEXT NOT NULL, " +
                    "`testEvidenceJson` TEXT NOT NULL, " +
                    "`listOrdinal` INTEGER NOT NULL DEFAULT 0, " +
                    "PRIMARY KEY(`id`))",
            )
            db.execSQL(
                "INSERT INTO `worker_cache_new` " +
                    "(`id`, `projectId`, `profileId`, `profileRevision`, `name`, `modelAlias`, " +
                    "`modelName`, `effort`, `brief`, `status`, `currentActivity`, `turn`, " +
                    "`createdAt`, `updatedAt`, `result`, `error`, `changedPathsJson`, " +
                    "`testEvidenceJson`, `listOrdinal`) " +
                    "SELECT `id`, `projectId`, `profileId`, `profileRevision`, `name`, `modelAlias`, " +
                    "`modelName`, `effort`, `brief`, `status`, `currentActivity`, `turn`, " +
                    "`createdAt`, `updatedAt`, `result`, `error`, `changedPathsJson`, " +
                    "`testEvidenceJson`, `listOrdinal` FROM `worker_cache`",
            )
            db.execSQL("DROP TABLE `worker_cache`")
            db.execSQL("ALTER TABLE `worker_cache_new` RENAME TO `worker_cache`")
            db.execSQL(
                "CREATE INDEX IF NOT EXISTS `index_worker_cache_createdAt` " +
                    "ON `worker_cache` (`createdAt`)",
            )
            db.execSQL(
                "CREATE INDEX IF NOT EXISTS `index_worker_cache_listOrdinal` " +
                    "ON `worker_cache` (`listOrdinal`)",
            )
        }
    }

    val ALL: Array<Migration> = arrayOf(MIGRATION_1_2, MIGRATION_2_3, MIGRATION_3_4)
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
