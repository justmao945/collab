package app.collab.director

import app.collab.InlineTestRunner
import app.collab.data.ChatStore
import app.collab.data.ContextCorruptionException
import app.collab.data.ContextStore
import app.collab.db.ContextCheckpointEntity
import app.collab.db.ContextEventEntity
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

class ContextStoreCorruptionTest {
    private suspend fun expectCorruption(block: suspend () -> Unit): ContextCorruptionException {
        try {
            block()
        } catch (e: ContextCorruptionException) {
            return e
        }
        fail("Expected persisted context corruption to be surfaced")
        error("unreachable")
    }

    @Test
    fun missingCheckpointIsBenignEmptyContext() = runTest {
        val store = ContextStore(EngineFakeContextDao(), InlineTestRunner) { 42L }
        val loaded = store.load()
        assertTrue(loaded.messages.isEmpty())
        assertEquals(null, loaded.digest)
        assertEquals(0L, loaded.lastPromptTokens)
        assertEquals(0, loaded.eventCount)
        assertTrue(store.loadRepairedAndPersist().messages.isEmpty())
    }

    @Test
    fun malformedCheckpointSurfacesBoundedErrorAndPreservesBytes() = runTest {
        val dao = EngineFakeContextDao()
        val badJson = """[{"role":"user","content":"""
        dao.putCheckpoint(
            ContextCheckpointEntity(
                id = 1,
                messagesJson = badJson,
                digest = "keep-digest",
                lastPromptTokens = 321,
                updatedAt = 7,
            ),
        )
        val store = ContextStore(dao, InlineTestRunner) { 42L }

        val error = expectCorruption { store.load() }
        assertTrue(error.message!!.length <= 200)
        assertTrue(error.message!!.contains("malformed"))
        assertFalse("error must not echo stored payload", error.message!!.contains("content"))
        assertEquals(badJson, dao.getCheckpoint()!!.messagesJson)
        assertEquals("keep-digest", dao.getCheckpoint()!!.digest)

        expectCorruption { store.loadRepairedAndPersist() }
        assertEquals("repair must not rewrite corrupt bytes", badJson, dao.getCheckpoint()!!.messagesJson)
        assertEquals("repair must not clear digest", "keep-digest", dao.getCheckpoint()!!.digest)
    }

    @Test
    fun malformedCheckpointElementSurfacesErrorInsteadOfDroppingMessage() = runTest {
        val dao = EngineFakeContextDao()
        val json = """[{"role":"user","content":"valid"},{"role":42}]"""
        dao.putCheckpoint(ContextCheckpointEntity(messagesJson = json))
        val store = ContextStore(dao, InlineTestRunner) { 42L }
        val error = expectCorruption { store.load() }
        assertTrue(error.message!!.contains("invalid message"))
        assertEquals(json, dao.getCheckpoint()!!.messagesJson)
    }

    @Test
    fun malformedEventSurfacesErrorInsteadOfReturningTruncatedContext() = runTest {
        val dao = EngineFakeContextDao()
        val checkpointJson = """[{"localId":"saved","role":"user","content":"checkpoint"}]"""
        dao.putCheckpoint(
            ContextCheckpointEntity(
                messagesJson = checkpointJson,
                digest = "d",
                lastPromptTokens = 77,
            ),
        )
        dao.insertEvent(ContextEventEntity(localId = "bad", messageJson = "{not-json", createdAt = 1))
        dao.insertEvent(
            ContextEventEntity(
                localId = "tail",
                messageJson = """{"localId":"tail","role":"assistant","content":"ok"}""",
                createdAt = 2,
            ),
        )
        val store = ContextStore(dao, InlineTestRunner) { 42L }

        val error = expectCorruption { store.load() }
        assertTrue(error.message!!.length <= 200)
        assertTrue(error.message!!.contains("event is malformed"))
        assertEquals(checkpointJson, dao.getCheckpoint()!!.messagesJson)
        assertEquals("tail must not be silently returned after a corrupt event", 2, dao.getEvents().size)
    }

    @Test
    fun enginePromptFailureSurfacesCorruptionWithoutProviderCallOrReset() = runBlocking {
        val fixture = DirectorEngineFixture()
        try {
            fixture.settings.saveApiKey("test-key")
            val badJson = """[{"role":"assistant","toolCalls":"""
            fixture.contextDao.putCheckpoint(
                ContextCheckpointEntity(messagesJson = badJson, digest = "d", lastPromptTokens = 99),
            )
            val kimi = RecoveryProbeKimiGateway()
            val engine = fixture.engine(kimi, fixture.tools(kimi))
            val promptId = ChatStore.newPromptId()
            fixture.chat.appendUserPrompt(promptId, "Keep my visible message")
            engine.enqueuePrompt(promptId)
            withTimeout(5_000) {
                while (
                    fixture.pendingDao.getById(promptId)?.status != ChatStore.PROMPT_DONE ||
                    engine.state.value.running
                ) {
                    delay(10)
                }
            }

            assertEquals("corrupt context must not reach the provider", 0, kimi.requestCount.get())
            val errorRow = fixture.chat.getMessage("error:$promptId")
            assertNotNull("corruption must surface via the visible error row", errorRow)
            assertEquals(ChatStore.STATUS_ERROR, errorRow!!.status)
            assertTrue(errorRow.content.contains("malformed"))
            assertTrue(errorRow.content.length <= 600)
            assertTrue(
                "visible local user timeline must be preserved",
                fixture.chat.timeline().any { it.role == "user" && it.content == "Keep my visible message" },
            )
            assertTrue(
                "no fabricated assistant answer may be persisted",
                fixture.chat.timeline().none { it.role == "assistant" && it.status == ChatStore.STATUS_COMPLETE },
            )
            assertEquals("corrupt checkpoint must not be destructively reset", badJson, fixture.contextDao.getCheckpoint()!!.messagesJson)
            expectCorruption { fixture.context.load() }
            Unit
        } finally {
            fixture.close()
        }
    }

    @Test
    fun recoverySurfacesCorruptionWithoutResettingPromptOrRequeueing() = runBlocking {
        val fixture = DirectorEngineFixture()
        try {
            fixture.settings.saveApiKey("test-key")
            val badJson = "not-json"
            fixture.contextDao.putCheckpoint(ContextCheckpointEntity(messagesJson = badJson, lastPromptTokens = 55))
            val promptId = ChatStore.newPromptId()
            fixture.chat.appendUserPrompt(promptId, "Pending before crash")
            fixture.chat.markPromptRunning(promptId)
            val kimi = RecoveryProbeKimiGateway()
            val engine = fixture.engine(kimi, fixture.tools(kimi))
            engine.startRecovery()
            withTimeout(5_000) {
                while (fixture.chat.getMessage("error:context") == null) delay(10)
            }
            val errorRow = fixture.chat.getMessage("error:context")!!
            assertEquals(ChatStore.STATUS_ERROR, errorRow.status)
            assertTrue(errorRow.content.contains("malformed"))
            assertTrue(errorRow.content.length <= 600)
            assertEquals(ChatStore.PROMPT_RUNNING, fixture.pendingDao.getById(promptId)?.status)
            assertEquals("recovery must not call a provider with corrupt context", 0, kimi.requestCount.get())
            assertEquals(badJson, fixture.contextDao.getCheckpoint()!!.messagesJson)
            assertFalse(engine.state.value.running)
        } finally {
            fixture.close()
        }
    }
}
