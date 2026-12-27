package app.collab.director

import app.collab.data.ChatStore
import app.collab.model.AgentSettings
import app.collab.model.ModelMessage
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class DirectorCompactionStateTest {
    @Test
    fun compactionClearsExposedPromptTokensImmediately() = runBlocking {
        val fixture = DirectorEngineFixture()
        try {
            fixture.settings.saveApiKey("director-test-key")
            fixture.settings.saveAgentSettings(AgentSettings(contextThresholdPercent = 10))
            fixture.context.saveCheckpoint(
                messages = listOf(
                    ModelMessage(
                        localId = "old:user",
                        role = "user",
                        content = "x".repeat(600_000),
                        createdAt = 1,
                    ),
                ),
                digest = null,
                lastPromptTokens = 500_000,
            )
            val started = kotlinx.coroutines.CompletableDeferred<Unit>()
            val kimi = SuspendingStreamKimiGateway("partial answer", started)
            val engine = fixture.engine(kimi, fixture.tools(kimi))
            engine.startRecovery()
            withTimeout(5_000) {
                while (engine.state.value.lastPromptTokens != 500_000L) delay(10)
            }

            val promptId = ChatStore.newPromptId()
            fixture.chat.appendUserPrompt(promptId, "Start a fresh compacted round")
            engine.enqueuePrompt(promptId)
            withTimeout(5_000) { started.await() }

            assertNull(
                "compaction must clear stale exposed prompt usage before streaming",
                engine.state.value.lastPromptTokens,
            )
            assertEquals(1, kimi.requestCount.get())

            engine.stopCurrent()
            withTimeout(5_000) {
                while (engine.state.value.running || engine.state.value.pendingTriggers > 0) delay(10)
            }
            assertNull(engine.state.value.lastPromptTokens)
            val loaded = fixture.context.load()
            assertEquals(0L, loaded.lastPromptTokens)
            assertNotNull("compaction must persist a digest", loaded.digest)
            assertTrue("old oversized message must leave the retained context", loaded.messages.size == 1)
        } finally {
            fixture.close()
        }
    }
}
