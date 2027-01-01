package app.collab.director

import app.collab.data.ChatStore
import app.collab.model.AgentSettings
import app.collab.model.ContextUsage
import app.collab.model.ModelMessage
import kotlin.math.roundToInt
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class DirectorCompactionStateTest {
    @Test
    fun compactionReplacesExposedTokensWithPersistedPostCompactionEstimate() = runTest {
        withContext(Dispatchers.Default) {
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

                val estimate = engine.state.value.lastPromptTokens
                assertNotNull(
                    "compaction must expose its post-compaction estimate, not null",
                    estimate,
                )
                val postEstimate = estimate!!
                assertTrue("estimate must drop sharply after compaction", postEstimate < 500_000L)
                assertTrue("estimate must stay positive", postEstimate > 0L)
                assertNull(
                    "old cached ratio must not stay paired with the new prompt count",
                    engine.state.value.lastCachedPromptTokens,
                )
                assertEquals(
                    "checkpoint persists the same post-compaction estimate",
                    postEstimate,
                    fixture.context.load().lastPromptTokens,
                )
                assertEquals(1, kimi.requestCount.get())

                engine.stopCurrent()
                withTimeout(5_000) {
                    while (engine.state.value.running || engine.state.value.pendingTriggers > 0) delay(10)
                }
                assertEquals(postEstimate, engine.state.value.lastPromptTokens)
                val loaded = fixture.context.load()
                assertEquals(postEstimate, loaded.lastPromptTokens)
                assertNotNull("compaction must persist a digest", loaded.digest)
                assertEquals("old oversized message must leave retained context", 1, loaded.messages.size)

                val threshold = fixture.settings.getAgentSettings().thresholdTokens
                val usage = ContextUsage.display(loaded.lastPromptTokens, threshold)
                assertNotNull(usage)
                val display = usage!!
                assertTrue("post-compaction ring must not report 100%", display.percent < 100)
                assertEquals(
                    "percent is round(used / threshold)",
                    ((loaded.lastPromptTokens.toDouble() / threshold) * 100.0)
                        .roundToInt()
                        .coerceIn(0, 100),
                    display.percent,
                )
                assertTrue(loaded.lastPromptTokens < threshold)
            } finally {
                fixture.close()
            }
        }
    }
}
