package app.collab

import androidx.test.ext.junit.runners.AndroidJUnit4
import app.collab.data.DocumentConflictException
import app.collab.data.TrackedActiveWorkers
import app.collab.db.PairedNodeEntity
import app.collab.db.ProjectEntity
import app.collab.db.TimelineMessageEntity
import app.collab.db.WorkerEntity
import app.collab.director.ContextRepair
import app.collab.model.ModelMessage
import app.collab.model.ModelToolCall
import app.collab.model.NodeEndpoint
import app.collab.model.NodeAgent
import app.collab.model.ProjectInfo
import app.collab.model.WorkerSummary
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

    private fun legacyWorker(id: String = "worker-legacy") = WorkerEntity(
        id = id,
        projectId = "p1",
        profileId = "prof-1",
        profileRevision = 3,
        name = "Builder",
        modelAlias = "kimi",
        modelName = "Kimi K2",
        effort = "high",
        brief = "Legacy secret brief",
        status = "idle",
        currentActivity = "",
        turn = 1,
        createdAt = 1000,
        updatedAt = 2000,
        result = "Legacy secret output",
        error = "",
        changedPathsJson = "[]",
        testEvidenceJson = "[]",
    )

    @Test
    fun databaseIsSqlCipherEncryptedPersistsV7DataAndDropsLegacyRemoteWorkerRows() {
        assertTrue(runBlocking { app.container.resetForTests(FakeUiNodeGateway(), FakeUiKimiGateway()) })
        val stores = app.container.stores!!
        val dbFile = app.getDatabasePath("collab.db")
        assertTrue(dbFile.isFile)
        val agent = NodeAgent(
            id = "small",
            name = "Small Worker",
            description = "Quick mechanical tasks",
            provider = "opencode-go",
            modelAlias = "deepseek-v4.1-flash",
            modelName = "DeepSeek V4.1 Flash",
            modelId = "deepseek-v4.1-flash",
            effort = "low",
            revision = 3,
            tier = "small",
            executor = "builtin",
            role = "",
            configured = true,
        )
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
            stores.cache.savePaired(CollabTestSupport.pairedNode())
            val paired = CollabTestSupport.pairedNode()
            stores.cache.catalog.replace(paired.nodeId, listOf(ProjectInfo("p1", "Project One")), listOf(agent))
            stores.cache.setTrackedActiveWorkers(
                TrackedActiveWorkers(paired.nodeId, paired.deviceId, setOf("active-w1")),
            )
            // Legacy v7 worker row exists before the app upgrade/open; open clears it.
            stores.database.workerDao().upsert(legacyWorker())
        }
        // Keep the fake Node aligned so a later foreground sync cannot hide cache persistence checks.
        (app.container.nodeGateway as FakeUiNodeGateway).apply {
            projects = listOf(ProjectInfo("p1", "Project One"))
            agents = listOf(agent)
        }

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
                "Legacy secret brief",
                "Legacy secret output",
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
        assertFalse(String(passphraseFile.readBytes(), Charsets.ISO_8859_1).contains("SQLite"))

        // Room schema stays at version 7; no destructive migration/reset happened.
        app.container.database!!.openHelper.readableDatabase.query("PRAGMA user_version").use { cursor ->
            assertTrue(cursor.moveToFirst())
            assertEquals(7, cursor.getInt(0))
        }

        runBlocking { app.container.closeForTests() }
        assertTrue(runBlocking { app.container.open() })
        val reopened = app.container.stores!!
        runBlocking {
            // Local chat/documents/todos/key and paired identity survive encryption reopen.
            assertEquals("Secret timeline history", reopened.database.timelineDao().getById("msg-1")?.content)
            assertEquals(listOf("Secret todo item"), reopened.todos.list().map { it.text })
            val doc = reopened.documents.get(docId)
            assertEquals("Version two content", doc?.content)
            assertEquals(2, doc?.version)
            assertEquals(listOf(2, 1), reopened.documents.versions(docId).map { it.version })
            assertEquals("super-secret-kimi-api-key", reopened.settings.readApiKey())
            assertTrue(reopened.settings.hasApiKey())
            assertEquals(CollabTestSupport.pairedNode(), reopened.cache.getPaired(CollabTestSupport.TEST_NODE_ID))
            assertTrue("read-only catalogs are in memory only", reopened.cache.catalog.projectsByNode.value.isEmpty())
            assertTrue("agent catalog is in memory only", reopened.cache.catalog.agentsByNode.value.isEmpty())
            assertEquals(
                "active-id tracker survives process restart and legacy cache cleanup",
                TrackedActiveWorkers(
                    CollabTestSupport.TEST_NODE_ID,
                    CollabTestSupport.TEST_DEVICE_ID,
                    setOf("active-w1"),
                ),
                reopened.cache.getTrackedActiveWorkers(CollabTestSupport.TEST_NODE_ID, CollabTestSupport.TEST_DEVICE_ID),
            )
            assertTrue("legacy persisted Worker rows are cleared on open", reopened.database.workerDao().getAll().isEmpty())
            assertTrue("WorkerSummary is never persisted into worker_cache", reopened.workers.snapshot().isEmpty())
        }

        runBlocking {
            val context = reopened.context
            context.append(ModelMessage(localId = "u1", role = "user", content = "Continue the task"))
            context.append(
                ModelMessage(
                    localId = "a1",
                    role = "assistant",
                    toolCalls = listOf(
                        ModelToolCall("call_1", "project_read", """{"id":"x"}"""),
                        ModelToolCall("call_2", "project_list", "{}"),
                    ),
                ),
            )
            context.append(
                ModelMessage(
                    localId = "t1",
                    role = "tool",
                    content = """{"ok":true}""",
                    toolCallId = "call_1",
                    name = "project_read",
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
            assertEquals(ContextRepair.CANCELLED_TOOL_RESULT, repaired.messages.last().content)
            reopenedAfterCrash.context.clear()
            assertTrue(reopenedAfterCrash.context.load().messages.isEmpty())
            assertEquals("Secret timeline history", reopenedAfterCrash.database.timelineDao().getById("msg-1")?.content)
            assertNotNull(reopenedAfterCrash.cache.getPaired(CollabTestSupport.TEST_NODE_ID))
        }
    }

    @Test
    fun workerSummariesAreInMemoryOnlyAndLegacyPairingRequiresExplicitRepair() = runBlocking {
        assertTrue(app.container.resetForTests(FakeUiNodeGateway(), FakeUiKimiGateway()))
        val stores = app.container.stores!!
        val paired = CollabTestSupport.pairedNode()
        stores.cache.savePaired(paired)
        stores.cache.setTrackedActiveWorkers(
            TrackedActiveWorkers(paired.nodeId, paired.deviceId, setOf("w-tracked")),
        )
        // Endpoint-only update preserves tracked active ids; identity change and unpair clear them.
        stores.cache.savePaired(
            paired.copy(endpoints = listOf(NodeEndpoint("lan", "ws://10.0.2.9:7443"))),
        )
        assertEquals(
            TrackedActiveWorkers(paired.nodeId, paired.deviceId, setOf("w-tracked")),
            stores.cache.getTrackedActiveWorkers(paired.nodeId, paired.deviceId),
        )
        stores.cache.savePaired(paired.copy(deviceId = "device-new"))
        assertNull(
            "node/device change must clear the active-id tracker",
            stores.cache.getTrackedActiveWorkers(paired.nodeId, "device-new"),
        )
        stores.cache.setTrackedActiveWorkers(
            TrackedActiveWorkers(paired.nodeId, "device-new", setOf("w-tracked")),
        )
        stores.cache.removePaired(paired.nodeId)
        assertNull(
            "local unpair must clear the active-id tracker",
            stores.cache.getTrackedActiveWorkers(paired.nodeId, "device-new"),
        )
        stores.cache.savePaired(paired)
        stores.database.timelineDao().upsert(
            TimelineMessageEntity(id = "local-chat", role = "user", content = "Keep local chat", createdAt = 1, status = "complete"),
        )
        val first = WorkerSummary(id = "w-z", name = "First", title = "First", status = "queued", createdAt = 1000)
        val second = WorkerSummary(id = "w-a", name = "Second", title = "Second", status = "running", createdAt = 1000)
        stores.workers.replaceAuthoritative(paired.nodeId, listOf(first, second))
        assertEquals(listOf("w-z", "w-a"), stores.workers.snapshot().map { it.id })
        stores.workers.mergeMutation(paired.nodeId, WorkerSummary(id = "w-new", title = "New task", status = "queued"))
        assertEquals(listOf("w-z", "w-a", "w-new"), stores.workers.snapshot().map { it.id })
        stores.workers.replaceAuthoritative(paired.nodeId, listOf(second, first))
        assertTrue(stores.database.workerDao().getAll().isEmpty())
        stores.cache.removePaired(paired.nodeId)

        // Reopen with legacy pre-nodeId paired_node row: hidden until explicit re-pair, local DB preserved.
        app.container.closeForTests()
        assertTrue(app.container.open())
        val legacyDb = app.container.database!!
        runBlocking {
            legacyDb.pairedNodeDao().put(
                PairedNodeEntity(
                    origin = "http://10.0.2.2:7443",
                    nodeName = "Legacy Node",
                    deviceId = CollabTestSupport.TEST_DEVICE_ID,
                    token = CollabTestSupport.TEST_TOKEN,
                    pairedAt = 100,
                ),
            )
            legacyDb.settingsDao().delete("paired_node_id")
            // Legacy remote cache rows must not reappear as live data after startup cleanup.
            legacyDb.projectDao().upsertAll(
                listOf(ProjectEntity(id = "legacy", name = "Legacy Project", updatedAt = 1)),
            )
        }
        app.container.closeForTests()
        assertTrue(app.container.open())
        val reopened = app.container.stores!!
        assertNull("legacy paired_node rows are cleared at startup", reopened.database!!.pairedNodeDao().get())
        assertTrue(reopened.cache.listPaired().isEmpty())
        assertTrue(reopened.database!!.projectDao().getAll().isEmpty())
        assertTrue(reopened.cache.catalog.projectsByNode.value.isEmpty())
        assertEquals(
            "Keep local chat",
            reopened.database.timelineDao().getById("local-chat")?.content,
        )
        assertTrue("in-memory summaries reset on process reopen", reopened.workers.snapshot().isEmpty())

        // Explicit new pairing stores the v2 pairing while local chat stays.
        reopened.cache.savePaired(CollabTestSupport.pairedNode())
        assertEquals(
            CollabTestSupport.pairedNode(),
            reopened.cache.getPaired(CollabTestSupport.TEST_NODE_ID),
        )
        assertTrue(reopened.cache.catalog.projectsByNode.value.isEmpty())
        assertEquals("Keep local chat", reopened.database.timelineDao().getById("local-chat")?.content)
        assertTrue(reopened.database.workerDao().getAll().isEmpty())
    }

    @Test
    fun corruptedPassphraseFailsClosedAndExplicitResetClearsOnlyNativeCollabData() {
        assertTrue(runBlocking { app.container.resetForTests(FakeUiNodeGateway(), FakeUiKimiGateway()) })
        val dbFile = app.getDatabasePath("collab.db")
        val passphraseFile = File(app.filesDir, "collab_db_passphrase.enc")
        runBlocking {
            val stores = app.container.stores!!
            stores.database.timelineDao().upsert(
                TimelineMessageEntity(id = "m1", role = "user", content = "Will be reset", createdAt = 1, status = "complete"),
            )
            stores.todos.add("Reset me")
            stores.documents.create("Doc", "Reset doc")
            stores.cache.savePaired(CollabTestSupport.pairedNode())
        }
        runBlocking { app.container.closeForTests() }
        assertTrue(passphraseFile.isFile)

        unrelatedFile = File(app.filesDir, "unrelated_keep.txt").apply { writeText("keep me") }
        val tampered = passphraseFile.readBytes().copyOf()
        tampered[tampered.lastIndex] = (tampered[tampered.lastIndex].toInt() xor 0x01).toByte()
        passphraseFile.writeBytes(tampered)

        assertFalse("Database must fail closed when the key is damaged", runBlocking { app.container.open() })
        assertNotNull(app.container.lastOpenError)
        assertNull(app.container.stores)
        assertNull(app.container.database)
        assertTrue("Failed open must not delete the encrypted database", dbFile.isFile)
        assertEquals(tampered.toList(), passphraseFile.readBytes().toList())

        assertTrue(runBlocking { app.container.resetLocalData() })
        val freshStores = app.container.stores
        assertNotNull(freshStores)
        assertNull(app.container.lastOpenError)
        runBlocking {
            assertTrue(freshStores!!.database.timelineDao().getById("m1") == null)
            assertTrue(freshStores.todos.list().isEmpty())
            assertTrue(freshStores.documents.getAll().isEmpty())
            assertTrue(freshStores.cache.listPaired().isEmpty())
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
        assertTrue(runBlocking { app.container.resetForTests(FakeUiNodeGateway(), FakeUiKimiGateway()) })
        val dbFile = app.getDatabasePath("collab.db")
        runBlocking { app.container.closeForTests() }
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
