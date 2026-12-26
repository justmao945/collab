package app.collab

import androidx.test.ext.junit.runners.AndroidJUnit4
import app.collab.data.DocumentConflictException
import app.collab.db.TimelineMessageEntity
import app.collab.director.ContextRepair
import app.collab.model.ModelMessage
import app.collab.model.ModelToolCall
import app.collab.model.ModelInfo
import app.collab.model.ProjectInfo
import app.collab.model.WorkerSnapshot
import app.collab.model.ChildProfile
import java.io.File
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class EncryptedDatabaseTest {
    private lateinit var app: CollabApplication
    private var unrelatedFile: File? = null

    @Before
    fun setUp() {
        app = CollabTestSupport.app()
    }

    @After
    fun tearDown() {
        runBlocking { app.container.closeForTests() }
        unrelatedFile?.delete()
    }

    @Test
    fun databaseIsSqlCipherEncryptedPersistsAcrossReopenAndEnforcesDocumentVersions() {
        assertTrue(runBlocking { app.container.resetForTests(FakeUiServerGateway(), FakeUiKimiGateway()) })
        val stores = app.container.stores!!
        val dbFile = app.getDatabasePath("collab.db")
        assertTrue(dbFile.isFile)

        var docId = ""
        runBlocking {
            stores.database.timelineDao().upsert(
                TimelineMessageEntity(
                    id = "msg-1",
                    role = "user",
                    content = "Secret timeline history",
                    createdAt = 10,
                    status = "complete",
                ),
            )
            stores.todos.add("Secret todo item")
            val doc = stores.documents.create("Plan", "Version one content")
            docId = doc.id
            val v2 = stores.documents.update(doc.id, "Plan", "Version two content", expectedVersion = 1)
            assertEquals(2, v2.version)
            val conflict = runCatching {
                stores.documents.update(doc.id, "Plan", "stale", expectedVersion = 1)
            }.exceptionOrNull()
            assertTrue(conflict is DocumentConflictException)
            assertEquals(listOf(2, 1), stores.documents.versions(doc.id).map { it.version })
            stores.settings.saveApiKey("super-secret-kimi-api-key")
            stores.cache.replaceProjects(listOf(ProjectInfo("p1", "Project One", true)))
            stores.cache.replaceModels(
                listOf(ModelInfo("kimi", "Kimi K2", "kimi", "k2", listOf("low", "high"), "high")),
            )
            stores.cache.replaceProfiles(
                listOf(
                    ChildProfile(
                        id = "prof-1",
                        slug = "builder",
                        name = "Builder",
                        intendedUse = "Code",
                        prompt = "Prompt",
                        modelAlias = "kimi",
                        effort = "high",
                        toolPolicy = "read_write",
                        revision = 3,
                    ),
                ),
            )
            stores.cache.replaceWorkers(
                listOf(
                    WorkerSnapshot(
                        id = "worker-1",
                        projectId = "p1",
                        profileId = "prof-1",
                        name = "Builder",
                        modelAlias = "kimi",
                        modelName = "Kimi K2",
                        effort = "high",
                        brief = "Secret worker brief",
                        status = "idle",
                        result = "Finished",
                        createdAt = 1000,
                        updatedAt = 2000,
                        changedPaths = listOf("a.kt"),
                        testEvidence = listOf("unit"),
                    ),
                ),
            )
            stores.cache.savePaired(CollabTestSupport.pairedServer())
        }
        // Keep the fake server's authoritative snapshot aligned with what was seeded so the
        // post-reopen background sync cannot replace the cached snapshots with empty lists.
        (app.container.serverGateway as FakeUiServerGateway).apply {
            projects = listOf(ProjectInfo("p1", "Project One", true))
            models = listOf(ModelInfo("kimi", "Kimi K2", "kimi", "k2", listOf("low", "high"), "high"))
            profiles = listOf(
                ChildProfile(
                    id = "prof-1",
                    slug = "builder",
                    name = "Builder",
                    intendedUse = "Code",
                    prompt = "Prompt",
                    modelAlias = "kimi",
                    effort = "high",
                    toolPolicy = "read_write",
                    revision = 3,
                ),
            )
            workers = listOf(
                WorkerSnapshot(
                    id = "worker-1",
                    projectId = "p1",
                    profileId = "prof-1",
                    name = "Builder",
                    modelAlias = "kimi",
                    modelName = "Kimi K2",
                    effort = "high",
                    brief = "Secret worker brief",
                    status = "idle",
                    result = "Finished",
                    createdAt = 1000,
                    updatedAt = 2000,
                    changedPaths = listOf("a.kt"),
                    testEvidence = listOf("unit"),
                ),
            )
        }

        // Raw SQLCipher files must never contain SQLite plaintext headers or stored plaintext.
        val rawFiles = listOf(
            dbFile,
            File(dbFile.path + "-wal"),
            File(dbFile.path + "-shm"),
        ).filter { it.isFile }
        assertTrue(rawFiles.isNotEmpty())
        for (file in rawFiles) {
            val bytes = file.readBytes()
            assertFalse(
                "Database file ${file.name} has a plaintext SQLite header",
                bytes.size >= 16 &&
                    String(bytes.copyOfRange(0, 15), Charsets.ISO_8859_1) == "SQLite format 3",
            )
            for (secret in listOf(
                "Secret timeline history",
                "super-secret-kimi-api-key",
                "Secret todo item",
                "Secret worker brief",
                "Version two content",
            )) {
                assertFalse(
                    "Encrypted database leaked plaintext $secret in ${file.name}",
                    bytes.containsSubsequence(secret.toByteArray()),
                )
            }
        }
        val passphraseFile = File(app.filesDir, "collab_db_passphrase.enc")
        assertTrue(passphraseFile.isFile)
        val passphraseBytes = passphraseFile.readBytes()
        assertFalse(String(passphraseBytes, Charsets.ISO_8859_1).contains("SQLite"))

        // Schema version is explicit and exported migrations remain versioned (Room version 2).
        app.container.database!!.openHelper.readableDatabase.query("PRAGMA user_version").use { cursor ->
            assertTrue(cursor.moveToFirst())
            assertEquals(2, cursor.getInt(0))
        }

        // Close and reopen with the Keystore-wrapped passphrase; all encrypted data persists.
        runBlocking { app.container.closeForTests() }
        assertTrue(runBlocking { app.container.open() })
        val reopened = app.container.stores!!
        runBlocking {
            val timeline = reopened.database.timelineDao().getById("msg-1")
            assertEquals("Secret timeline history", timeline?.content)
            assertEquals(listOf("Secret todo item"), reopened.todos.list().map { it.text })
            val doc = reopened.documents.get(docId)
            assertEquals("Version two content", doc?.content)
            assertEquals(2, doc?.version)
            assertEquals(listOf(2, 1), reopened.documents.versions(docId).map { it.version })
            assertEquals("super-secret-kimi-api-key", reopened.settings.readApiKey())
            assertTrue(reopened.settings.hasApiKey())
            assertEquals("Project One", reopened.cache.getProjects().single().name)
            assertEquals("Kimi K2", reopened.cache.getModels().single().name)
            assertEquals("Builder", reopened.cache.getProfiles().single().name)
            val worker = reopened.cache.getWorker("worker-1")!!
            assertEquals("Secret worker brief", worker.brief)
            assertEquals("Finished", worker.result)
            assertEquals(listOf("a.kt"), worker.changedPaths)
            assertEquals(CollabTestSupport.pairedServer(), reopened.cache.getPaired())
        }

        // Context checkpoint + tail survive process death and repair incomplete tool calls.
        runBlocking {
            val context = reopened.context
            context.append(
                ModelMessage(
                    localId = "u1",
                    role = "user",
                    content = "Continue the task",
                ),
            )
            context.append(
                ModelMessage(
                    localId = "a1",
                    role = "assistant",
                    toolCalls = listOf(
                        ModelToolCall("call_1", "document_read", """{"id":"x"}"""),
                        ModelToolCall("call_2", "document_list", "{}"),
                    ),
                ),
            )
            context.append(
                ModelMessage(
                    localId = "t1",
                    role = "tool",
                    content = """{"ok":true}""",
                    toolCallId = "call_1",
                    name = "document_read",
                ),
            )
        }
        runBlocking { app.container.closeForTests() }
        assertTrue(runBlocking { app.container.open() })
        val reopenedAfterCrash = app.container.stores!!
        runBlocking {
            val repaired = reopenedAfterCrash.context.loadRepairedAndPersist()
            assertEquals(4, repaired.messages.size)
            assertEquals("call_2", repaired.messages.last().toolCallId)
            assertEquals(
                ContextRepair.CANCELLED_TOOL_RESULT,
                repaired.messages.last().content,
            )
            reopenedAfterCrash.context.clear()
            assertTrue(reopenedAfterCrash.context.load().messages.isEmpty())
            // Explicit context reset keeps visible timeline untouched.
            assertEquals(
                "Secret timeline history",
                reopenedAfterCrash.database.timelineDao().getById("msg-1")?.content,
            )
            assertNotNull(reopenedAfterCrash.cache.getPaired())
        }
    }

    @Test
    fun workerListOrdinalPersistsSameMillisecondOrderAcrossEventsAndRestart() {
        assertTrue(runBlocking { app.container.resetForTests(FakeUiServerGateway(), FakeUiKimiGateway()) })
        val stores = app.container.stores!!
        val first = WorkerSnapshot(
            id = "w-z",
            projectId = "p1",
            profileId = "prof-1",
            name = "First",
            status = "queued",
            turn = 0,
            createdAt = 1000,
            updatedAt = 1000,
        )
        val second = WorkerSnapshot(
            id = "w-a",
            projectId = "p1",
            profileId = "prof-1",
            name = "Second",
            status = "queued",
            turn = 0,
            // Same epoch millisecond as first, but later nanosecond creation.
            createdAt = 1000,
            updatedAt = 1000,
        )
        runBlocking {
            // Authoritative snapshot order is [w-z, w-a], which differs from id order.
            stores.cache.replaceWorkers(listOf(first, second))
            assertEquals(listOf("w-z", "w-a"), stores.cache.getWorkers().map { it.id })
            assertEquals(
                listOf("w-z", "w-a"),
                stores.database.workerDao().getAll().map { it.id },
            )

            // In-place status update preserves position.
            stores.cache.upsertWorker(second.copy(status = "running", updatedAt = 2000))
            assertEquals(listOf("w-z", "w-a"), stores.cache.getWorkers().map { it.id })

            // Mutation response inserts only when absent; stale queued replay cannot overwrite.
            assertTrue(
                stores.cache.insertWorkerIfAbsent(
                    second.copy(id = "w-new", createdAt = 500, updatedAt = 500),
                ),
            )
            assertFalse(
                stores.cache.insertWorkerIfAbsent(
                    second.copy(status = "queued", updatedAt = 1500),
                ),
            )
            assertEquals("running", stores.cache.getWorker("w-a")?.status)
            // New worker appended even though its timestamp is earlier.
            assertEquals(listOf("w-z", "w-a", "w-new"), stores.cache.getWorkers().map { it.id })

            // Next authoritative snapshot replaces both content and ordinal order.
            stores.cache.replaceWorkers(
                listOf(
                    second.copy(id = "w-new"),
                    first,
                    second.copy(status = "idle", updatedAt = 3000),
                ),
            )
            assertEquals(listOf("w-new", "w-z", "w-a"), stores.cache.getWorkers().map { it.id })
        }

        runBlocking { app.container.closeForTests() }
        assertTrue(runBlocking { app.container.open() })
        runBlocking {
            val reopened = app.container.stores!!.cache
            assertEquals(listOf("w-new", "w-z", "w-a"), reopened.getWorkers().map { it.id })
            assertEquals(
                listOf("w-new", "w-z", "w-a"),
                app.container.stores!!.database.workerDao().getAll().map { it.id },
            )
            assertEquals("idle", reopened.getWorker("w-a")?.status)
        }
    }

    @Test
    fun corruptedPassphraseFailsClosedAndExplicitResetClearsOnlyNativeCollabData() {
        assertTrue(runBlocking { app.container.resetForTests(FakeUiServerGateway(), FakeUiKimiGateway()) })
        val dbFile = app.getDatabasePath("collab.db")
        val passphraseFile = File(app.filesDir, "collab_db_passphrase.enc")
        runBlocking {
            val stores = app.container.stores!!
            stores.database.timelineDao().upsert(
                TimelineMessageEntity(
                    id = "m1",
                    role = "user",
                    content = "Will be reset",
                    createdAt = 1,
                    status = "complete",
                ),
            )
            stores.todos.add("Reset me")
            stores.documents.create("Doc", "Reset doc")
            stores.cache.savePaired(CollabTestSupport.pairedServer())
        }
        runBlocking { app.container.closeForTests() }
        assertTrue(passphraseFile.isFile)

        unrelatedFile = File(app.filesDir, "unrelated_keep.txt").apply { writeText("keep me") }

        // Corrupt the Keystore-wrapped passphrase envelope.
        val tampered = passphraseFile.readBytes().copyOf()
        tampered[tampered.lastIndex] = (tampered[tampered.lastIndex].toInt() xor 0x01).toByte()
        passphraseFile.writeBytes(tampered)

        assertFalse("Database must fail closed when the key is damaged", runBlocking { app.container.open() })
        assertNotNull(app.container.lastOpenError)
        assertNull(app.container.stores)
        assertNull(app.container.database)
        assertTrue("Failed open must not delete the encrypted database", dbFile.isFile)
        assertEquals(tampered.toList(), passphraseFile.readBytes().toList())

        // Explicit reset recreates fresh native collab data only.
        assertTrue(runBlocking { app.container.resetLocalData() })
        val freshStores = app.container.stores
        assertNotNull(freshStores)
        assertNull(app.container.lastOpenError)
        runBlocking {
            assertTrue(freshStores!!.database.timelineDao().getById("m1") == null)
            assertTrue(freshStores.todos.list().isEmpty())
            assertTrue(freshStores.documents.getAll().isEmpty())
            assertNull(freshStores.cache.getPaired())
            assertNull(freshStores.settings.readApiKey())
        }
        assertTrue(passphraseFile.isFile)
        val freshDbBytes = dbFile.readBytes()
        assertFalse(
            freshDbBytes.size >= 16 &&
                String(freshDbBytes.copyOfRange(0, 15), Charsets.ISO_8859_1) == "SQLite format 3",
        )
        assertTrue(unrelatedFile!!.isFile)
        assertEquals("keep me", unrelatedFile!!.readText())
    }

    @Test
    fun plaintextDatabaseFileRejectedWhenPassphraseIsValid() {
        assertTrue(runBlocking { app.container.resetForTests(FakeUiServerGateway(), FakeUiKimiGateway()) })
        val dbFile = app.getDatabasePath("collab.db")
        runBlocking { app.container.closeForTests() }
        // Replace the encrypted database with an unencrypted SQLite header file.
        dbFile.writeBytes("SQLite format 3\u0000".toByteArray(Charsets.ISO_8859_1) + ByteArray(4096))
        assertFalse("Plaintext database must not open", runBlocking { app.container.open() })
        assertNotNull(app.container.lastOpenError)
        assertNull(app.container.database)
        assertTrue(runBlocking { app.container.resetLocalData() })
        assertNotNull(app.container.stores)
    }

    private fun ByteArray.containsSubsequence(needle: ByteArray): Boolean {
        if (needle.isEmpty()) return true
        if (needle.size > size) return false
        outer@ for (start in 0..size - needle.size) {
            for (offset in needle.indices) {
                if (this[start + offset] != needle[offset]) continue@outer
            }
            return true
        }
        return false
    }
}
