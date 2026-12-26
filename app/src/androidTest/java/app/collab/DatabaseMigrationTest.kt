package app.collab

import androidx.room.testing.MigrationTestHelper
import androidx.sqlite.db.framework.FrameworkSQLiteOpenHelperFactory
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import app.collab.db.CollabDatabase
import app.collab.db.CollabMigrations
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class DatabaseMigrationTest {
    @get:Rule
    val helper: MigrationTestHelper = MigrationTestHelper(
        InstrumentationRegistry.getInstrumentation(),
        CollabDatabase::class.java.canonicalName,
        FrameworkSQLiteOpenHelperFactory(),
    )

    @After
    fun tearDown() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        context.deleteDatabase(WITH_PAIRING_DB)
        context.deleteDatabase(WITHOUT_PAIRING_DB)
    }

    @Test
    fun migration2To4PreservesLocalDataClearsOldPairingAndDropsObsoleteCacheFields() {
        helper.createDatabase(WITH_PAIRING_DB, 2).use { db ->
            db.execSQL(
                "INSERT INTO timeline_messages " +
                    "(id, role, content, createdAt, status, kind, refId, title, reasoning) " +
                    "VALUES ('msg-1','user','Keep chat',10,'complete','chat',NULL,NULL,NULL)",
            )
            db.execSQL(
                "INSERT INTO todos (id, text, done, createdAt, updatedAt) " +
                    "VALUES ('todo-1','Keep todo',0,20,20)",
            )
            db.execSQL(
                "INSERT INTO documents (id, title, content, version, createdAt, updatedAt) " +
                    "VALUES ('doc-1','Keep doc','Body text',2,30,31)",
            )
            db.execSQL(
                "INSERT INTO document_versions (documentId, version, title, content, createdAt) " +
                    "VALUES ('doc-1',1,'Keep doc','Old body',30)",
            )
            db.execSQL("INSERT INTO settings (key, value) VALUES ('agent_effort','max')")
            db.execSQL(
                "INSERT INTO sync_state (id, epoch, lastSeq, headSeq, updatedAt) " +
                    "VALUES (1,'old-epoch',5,5,40)",
            )
            db.execSQL(
                "INSERT INTO paired_server " +
                    "(id, origin, spki, serverName, deviceId, token, pairedAt) " +
                    "VALUES (1,'https://192.168.1.20:7443'," +
                    "'AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA='," +
                    "'Old TLS Server','device-old','old-token',50)",
            )
            db.execSQL(
                "INSERT INTO profile_cache " +
                    "(id, slug, name, intendedUse, prompt, modelAlias, effort, toolPolicy, " +
                    "defaultProjectId, revision, archived, updatedAt) " +
                    "VALUES ('prof-1','builder','Builder','Code','Prompt','kimi','high'," +
                    "'read_write','p1',3,0,60)",
            )
            db.execSQL(
                "INSERT INTO worker_cache " +
                    "(id, projectId, profileId, profileRevision, name, modelAlias, modelName, " +
                    "effort, toolPolicy, brief, status, currentActivity, turn, createdAt, " +
                    "updatedAt, result, error, changedPathsJson, testEvidenceJson, listOrdinal) " +
                    "VALUES ('worker-1','p1','prof-1',3,'Builder','kimi','Kimi K2','high'," +
                    "'read_write','Keep worker','idle','Working',2,100,200,'Finished',NULL," +
                    "'[\"a.kt\"]','[\"unit\"]',7)",
            )
        }

        val migrated = helper.runMigrationsAndValidate(
            WITH_PAIRING_DB,
            4,
            true,
            CollabMigrations.MIGRATION_2_3,
            CollabMigrations.MIGRATION_3_4,
        )
        migrated.use { db ->
            assertEquals(
                listOf("id", "origin", "serverName", "deviceId", "token", "pairedAt"),
                columns(db, "paired_server"),
            )
            assertEquals(
                listOf(
                    "id", "slug", "name", "intendedUse", "prompt", "modelAlias", "effort",
                    "revision", "archived", "updatedAt",
                ),
                columns(db, "profile_cache"),
            )
            assertEquals(
                listOf(
                    "id", "projectId", "profileId", "profileRevision", "name", "modelAlias",
                    "modelName", "effort", "brief", "status", "currentActivity", "turn",
                    "createdAt", "updatedAt", "result", "error", "changedPathsJson",
                    "testEvidenceJson", "listOrdinal",
                ),
                columns(db, "worker_cache"),
            )
            assertFalse("legacy spki column must be gone", columns(db, "paired_server").contains("spki"))
            assertFalse("profile toolPolicy must be gone", columns(db, "profile_cache").contains("toolPolicy"))
            assertFalse(
                "profile defaultProjectId must be gone",
                columns(db, "profile_cache").contains("defaultProjectId"),
            )
            assertFalse("worker toolPolicy must be gone", columns(db, "worker_cache").contains("toolPolicy"))

            db.query("SELECT COUNT(*) FROM paired_server").use { cursor ->
                assertTrue(cursor.moveToFirst())
                assertEquals("old HTTPS pairing must be cleared", 0, cursor.getInt(0))
            }
            db.query("SELECT COUNT(*) FROM sync_state").use { cursor ->
                assertTrue(cursor.moveToFirst())
                assertEquals(0, cursor.getInt(0))
            }

            db.query("SELECT content FROM timeline_messages WHERE id = 'msg-1'").use { cursor ->
                assertTrue(cursor.moveToFirst())
                assertEquals("Keep chat", cursor.getString(0))
                assertFalse(cursor.moveToNext())
            }
            db.query("SELECT text, done FROM todos WHERE id = 'todo-1'").use { cursor ->
                assertTrue(cursor.moveToFirst())
                assertEquals("Keep todo", cursor.getString(0))
                assertEquals(0, cursor.getInt(1))
            }
            db.query("SELECT title, content, version FROM documents WHERE id = 'doc-1'").use { cursor ->
                assertTrue(cursor.moveToFirst())
                assertEquals("Keep doc", cursor.getString(0))
                assertEquals("Body text", cursor.getString(1))
                assertEquals(2, cursor.getInt(2))
            }
            db.query(
                "SELECT title, content FROM document_versions " +
                    "WHERE documentId = 'doc-1' AND version = 1",
            ).use { cursor ->
                assertTrue(cursor.moveToFirst())
                assertEquals("Keep doc", cursor.getString(0))
                assertEquals("Old body", cursor.getString(1))
            }
            db.query("SELECT value FROM settings WHERE key = 'agent_effort'").use { cursor ->
                assertTrue(cursor.moveToFirst())
                assertEquals("max", cursor.getString(0))
            }
            db.query("SELECT value FROM settings WHERE key = 'pairing_reset_for_http'").use { cursor ->
                assertTrue("migrated paired users need a clear fresh-pair notice", cursor.moveToFirst())
                assertEquals("1", cursor.getString(0))
            }
            db.query(
                "SELECT name, modelAlias, effort, revision FROM profile_cache WHERE id = 'prof-1'",
            ).use { cursor ->
                assertTrue(cursor.moveToFirst())
                assertEquals("Builder", cursor.getString(0))
                assertEquals("kimi", cursor.getString(1))
                assertEquals("high", cursor.getString(2))
                assertEquals(3, cursor.getInt(3))
            }
            db.query(
                "SELECT brief, status, result, changedPathsJson, testEvidenceJson, listOrdinal " +
                    "FROM worker_cache WHERE id = 'worker-1'",
            ).use { cursor ->
                assertTrue(cursor.moveToFirst())
                assertEquals("Keep worker", cursor.getString(0))
                assertEquals("idle", cursor.getString(1))
                assertEquals("Finished", cursor.getString(2))
                assertEquals("[\"a.kt\"]", cursor.getString(3))
                assertEquals("[\"unit\"]", cursor.getString(4))
                assertEquals(7, cursor.getInt(5))
            }

            val workerIndexes = mutableListOf<String>()
            db.query("PRAGMA index_list(`worker_cache`)").use { cursor ->
                val nameIndex = cursor.getColumnIndexOrThrow("name")
                while (cursor.moveToNext()) workerIndexes += cursor.getString(nameIndex)
            }
            assertTrue(workerIndexes.contains("index_worker_cache_createdAt"))
            assertTrue(workerIndexes.contains("index_worker_cache_listOrdinal"))

            // A fresh plaintext HTTP pairing fits the new schema.
            db.execSQL(
                "INSERT INTO paired_server (id, origin, serverName, deviceId, token, pairedAt) " +
                    "VALUES (1,'http://192.168.1.20:7443','New HTTP Server','device-new','new-token',60)",
            )
            db.query(
                "SELECT origin, serverName, deviceId, token, pairedAt FROM paired_server WHERE id = 1",
            ).use { cursor ->
                assertTrue(cursor.moveToFirst())
                assertEquals("http://192.168.1.20:7443", cursor.getString(0))
                assertEquals("New HTTP Server", cursor.getString(1))
                assertEquals("device-new", cursor.getString(2))
                assertEquals("new-token", cursor.getString(3))
                assertEquals(60L, cursor.getLong(4))
            }
        }
    }

    @Test
    fun migration2To4WithoutOldPairingDoesNotSetResetNotice() {
        helper.createDatabase(WITHOUT_PAIRING_DB, 2).use { db ->
            db.execSQL("INSERT INTO settings (key, value) VALUES ('agent_effort','high')")
        }

        val migrated = helper.runMigrationsAndValidate(
            WITHOUT_PAIRING_DB,
            4,
            true,
            CollabMigrations.MIGRATION_2_3,
            CollabMigrations.MIGRATION_3_4,
        )
        migrated.use { db ->
            db.query("SELECT COUNT(*) FROM paired_server").use { cursor ->
                assertTrue(cursor.moveToFirst())
                assertEquals(0, cursor.getInt(0))
            }
            db.query("SELECT COUNT(*) FROM settings WHERE key = 'pairing_reset_for_http'").use { cursor ->
                assertTrue(cursor.moveToFirst())
                assertEquals(0, cursor.getInt(0))
            }
            db.query("SELECT value FROM settings WHERE key = 'agent_effort'").use { cursor ->
                assertTrue(cursor.moveToFirst())
                assertEquals("high", cursor.getString(0))
            }
        }
    }

    private fun columns(db: androidx.sqlite.db.SupportSQLiteDatabase, table: String): List<String> {
        val result = mutableListOf<String>()
        db.query("PRAGMA table_info(`$table`)").use { cursor ->
            val nameIndex = cursor.getColumnIndexOrThrow("name")
            while (cursor.moveToNext()) result += cursor.getString(nameIndex)
        }
        return result
    }

    private companion object {
        const val WITH_PAIRING_DB = "migration-2-4-with-pairing.db"
        const val WITHOUT_PAIRING_DB = "migration-2-4-without-pairing.db"
    }
}
