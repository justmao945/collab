package app.collab.data

import android.database.Cursor
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import app.collab.db.CollabDatabase
import app.collab.storage.CollabCipher
import app.collab.storage.SecretBox
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class MemoryDaoTest {
    private lateinit var db: CollabDatabase
    private lateinit var store: MemoryStore

    private object PassthroughCipher : CollabCipher {
        override fun encrypt(plaintext: ByteArray): ByteArray = plaintext
        override fun decrypt(envelope: ByteArray): ByteArray = envelope
    }

    @Before
    fun setUp() {
        db = Room.inMemoryDatabaseBuilder(
            ApplicationProvider.getApplicationContext(),
            CollabDatabase::class.java,
        )
            .allowMainThreadQueries()
            .fallbackToDestructiveMigration()
            .build()
        val settings = SettingsStore(db.settingsDao(), SecretBox(PassthroughCipher))
        store = MemoryStore(db.memoryDao(), settings, { 50_000L }, WordSegmenters.default())
    }

    @After
    fun tearDown() {
        db.close()
    }

    private fun sqliteMaster(type: String, name: String): List<String> {
        val out = ArrayList<String>()
        db.openHelper.readableDatabase.query(
            "SELECT sql FROM sqlite_master WHERE type = ? AND name LIKE ?",
            arrayOf(type, name),
        ).use { cursor: Cursor ->
            while (cursor.moveToNext()) {
                out += cursor.getString(0).orEmpty()
            }
        }
        return out
    }

    @Test
    fun roomV8CreatesMemoryAndExternalContentFtsTables() {
        val version = db.openHelper.readableDatabase.version
        assertEquals(8, version)
        val memorySql = sqliteMaster("table", "memory").joinToString("\n")
        val ftsSql = sqliteMaster("table", "memory_fts").joinToString("\n")
        assertTrue(memorySql, memorySql.contains("`searchTokens` TEXT NOT NULL"))
        assertTrue(ftsSql, ftsSql.contains("USING FTS4"))
        assertTrue(ftsSql, ftsSql.contains("content=`memory`"))
        assertTrue(ftsSql, ftsSql.contains("tokenize=unicode61"))
        runBlocking { assertNull(db.settingsDao().get("director_memory_v1")) }
    }

    @Test
    fun icuTokenizedFtsSearchSupportsZhEnPrefixScopingAndUpdates() = runBlocking {
        store.write("账单金额", "账单页面金额格式化说明", "p1")
        store.write("天气", "今天天气不错", "p1")
        store.write("billing", "Billing page amount formatting", null)
        store.write("other", "weather forecast tomorrow", null)

        assertEquals("账单金额", store.search("金额格式", projectId = "p1").entries.first().entry.key)
        assertEquals("billing", store.search("billing amount").entries.first().entry.key)
        assertTrue(
            "project scope must not leak another project",
            store.search("账单", projectId = "p2").entries.isEmpty(),
        )
        assertTrue(
            "global search must not include project entries",
            store.search("账单", projectId = null).entries.isEmpty(),
        )

        store.write("billing", "Invoice round-up instead", null)
        assertEquals("billing", store.search("invoice").entries.first().entry.key)
        assertTrue("old FTS terms are replaced on update", store.search("formatting").entries.none {
            it.entry.key == "billing"
        })
        store.write("prefix", "prefabricated token", null)
        assertEquals("prefix", store.search("prefab").entries.first().entry.key)
        assertTrue(store.forget("prefix", null))
        assertTrue(store.search("prefab").entries.isEmpty())

        store.write("temp", "temporary searchable value", null)
        assertTrue(store.applyConsolidation(MemoryConsolidationPlan(drop = listOf("temp")), 60_000L))
        assertTrue(store.search("searchable").entries.isEmpty())
        assertNotNull(store.search("invoice").entries.firstOrNull())
    }
}
