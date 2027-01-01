package app.collab.db

import android.content.Context
import androidx.room.Room
import androidx.sqlite.db.SupportSQLiteDatabase
import androidx.sqlite.db.SupportSQLiteOpenHelper
import androidx.sqlite.db.framework.FrameworkSQLiteOpenHelperFactory
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import java.util.UUID
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith

/**
 * Creates a real on-disk Room v8 schema from the exported 8.json asset, migrates it in place
 * through Room's database builder with MIGRATION_8_9, and verifies rows plus the new column.
 */
@RunWith(AndroidJUnit4::class)
class RoomMigration8To9Test {
    private lateinit var context: Context
    private lateinit var dbName: String
    private var database: CollabDatabase? = null

    @Before
    fun setUp() {
        context = InstrumentationRegistry.getInstrumentation().targetContext
        dbName = "room-migration-8-9-${UUID.randomUUID()}.db"
        context.deleteDatabase(dbName)
    }

    @After
    fun tearDown() {
        database?.close()
        database = null
        context.deleteDatabase(dbName)
    }

    @Test
    fun migratesOnDiskRoom8DatabaseTo9WithoutLosingRows() {
        createV8Database(context, dbName)

        val opened = Room.databaseBuilder(context, CollabDatabase::class.java, dbName)
            .addMigrations(MIGRATION_8_9)
            .allowMainThreadQueries()
            .build()
        database = opened

        runBlocking {
            val dao = opened.timelineDao()
            val rows = dao.observeAll().first()
            assertEquals(listOf(USER_ID, ASSISTANT_ID), rows.map { it.id })

            val user = dao.getById(USER_ID)!!
            assertEquals("user", user.role)
            assertEquals("hello v8", user.content)
            assertEquals(1_000L, user.createdAt)
            assertNull(user.replyMetrics)

            val assistant = dao.getById(ASSISTANT_ID)!!
            assertEquals("assistant", assistant.role)
            assertEquals("reply v8", assistant.content)
            assertEquals(2_000L, assistant.createdAt)
            assertNull(assistant.replyMetrics)

            val metricsJson =
                """{"durationMs":3400,"promptTokens":1000,"cachedTokens":400,"completionTokens":100}"""
            dao.upsert(assistant.copy(replyMetrics = metricsJson))
            assertEquals(metricsJson, dao.getById(ASSISTANT_ID)!!.replyMetrics)

            dao.upsert(
                TimelineMessageEntity(
                    id = "assistant-new",
                    role = "assistant",
                    content = "new reply",
                    createdAt = 3_000L,
                    status = "complete",
                    kind = "chat",
                    replyMetrics = metricsJson,
                ),
            )
            assertEquals(metricsJson, dao.getById("assistant-new")!!.replyMetrics)
        }

        opened.openHelper.readableDatabase.query("PRAGMA user_version").use { cursor ->
            assertTrue(cursor.moveToFirst())
            assertEquals(9, cursor.getInt(0))
        }
    }

    private fun createV8Database(context: Context, name: String) {
        val schema = loadSchema()
        val databaseJson = schema.getJSONObject("database")
        assertEquals(8, databaseJson.getInt("version"))
        val helper = FrameworkSQLiteOpenHelperFactory().create(
            SupportSQLiteOpenHelper.Configuration.builder(context)
                .name(name)
                .callback(object : SupportSQLiteOpenHelper.Callback(8) {
                    override fun onCreate(db: SupportSQLiteDatabase) {
                        val entities = databaseJson.getJSONArray("entities")
                        for (i in 0 until entities.length()) {
                            val entity = entities.getJSONObject(i)
                            val tableName = entity.getString("tableName")
                            db.execSQL(
                                entity.getString("createSql").replace(TABLE_NAME, tableName),
                            )
                            val indices = entity.optJSONArray("indices")
                            if (indices != null) {
                                for (j in 0 until indices.length()) {
                                    val index = indices.getJSONObject(j)
                                    db.execSQL(
                                        index.getString("createSql").replace(TABLE_NAME, tableName),
                                    )
                                }
                            }
                            val triggers = entity.optJSONArray("contentSyncTriggers")
                            if (triggers != null) {
                                for (j in 0 until triggers.length()) {
                                    db.execSQL(triggers.getString(j))
                                }
                            }
                        }
                        val views = databaseJson.optJSONArray("views")
                        if (views != null) {
                            for (i in 0 until views.length()) {
                                val view = views.getJSONObject(i)
                                val viewName = view.getString("viewName")
                                db.execSQL(view.getString("createSql").replace(TABLE_NAME, viewName))
                            }
                        }
                        val setupQueries = databaseJson.getJSONArray("setupQueries")
                        for (i in 0 until setupQueries.length()) {
                            db.execSQL(setupQueries.getString(i))
                        }

                        db.execSQL(
                            "INSERT INTO timeline_messages " +
                                "(id, role, content, createdAt, status, kind) VALUES (?, ?, ?, ?, ?, ?)",
                            arrayOf(USER_ID, "user", "hello v8", 1_000L, "complete", "chat"),
                        )
                        db.execSQL(
                            "INSERT INTO timeline_messages " +
                                "(id, role, content, createdAt, status, kind) VALUES (?, ?, ?, ?, ?, ?)",
                            arrayOf(ASSISTANT_ID, "assistant", "reply v8", 2_000L, "complete", "chat"),
                        )
                    }

                    override fun onUpgrade(
                        db: SupportSQLiteDatabase,
                        oldVersion: Int,
                        newVersion: Int,
                    ) = Unit
                })
                .build(),
        )
        try {
            helper.writableDatabase
        } finally {
            helper.close()
        }
    }

    private fun loadSchema(): JSONObject {
        // Test APK assets carry the exported Room schema directory from app/build.gradle.kts.
        val testAssets = InstrumentationRegistry.getInstrumentation().context.assets
        val raw = testAssets.open("$SCHEMA_DIR/8.json")
            .bufferedReader()
            .use { it.readText() }
        return JSONObject(raw)
    }

    private companion object {
        const val SCHEMA_DIR = "app.collab.db.CollabDatabase"
        const val TABLE_NAME = "\${TABLE_NAME}"
        const val USER_ID = "user-1"
        const val ASSISTANT_ID = "assistant-1"
    }
}
