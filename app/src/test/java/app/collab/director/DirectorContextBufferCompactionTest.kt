package app.collab.director

import app.collab.model.AgentSettings
import app.collab.model.ModelMessage
import app.collab.model.ModelToolCall
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class DirectorContextBufferCompactionTest {
    private val settings = AgentSettings(contextThresholdPercent = 10)
    private val threshold = settings.thresholdTokens
    private val systemPrompt = "System prompt"

    @Test
    fun shakingOnlyUpdatesEstimateAndNeverCallsSummarizerOrExtraction() = runTest {
        val fixture = DirectorEngineFixture()
        try {
            val buffer = DirectorContextBuffer(fixture.chat, fixture.context, { 100L })
            val hugeTool = "a".repeat((threshold * 4).toInt())
            val messages = listOf(
                ModelMessage(localId = "old-user", role = "user", content = "start"),
                ModelMessage(
                    localId = "old-call",
                    role = "assistant",
                    toolCalls = listOf(ModelToolCall("c1", "project", """{"action":"read"}""")),
                ),
                ModelMessage(
                    localId = "old-tool",
                    role = "tool",
                    content = hugeTool,
                    toolCallId = "c1",
                    name = "project",
                ),
                ModelMessage(localId = "old-answer", role = "assistant", content = "old answer"),
                ModelMessage(localId = "recent-user", role = "user", content = "recent question"),
                ModelMessage(localId = "recent-answer", role = "assistant", content = "recent answer"),
            )
            val work = WorkingContext(messages.toMutableList(), digest = null, lastPromptTokens = 0L)
            var summarizerCalls = 0
            var extracted: List<ModelMessage>? = null
            val changed = buffer.maybeCompact(
                work = work,
                agentSettings = settings,
                systemPrompt = systemPrompt,
                summarizer = ContextSummarizer { _, _ ->
                    summarizerCalls++
                    "SHOULD_NOT_BE_CALLED"
                },
            ) { removed -> extracted = removed }

            assertTrue(changed)
            assertEquals("shaking-only must not call the LLM summarizer", 0, summarizerCalls)
            assertNull("shaking-only must not trigger memory extraction", extracted)
            assertEquals(6, work.messages.size)
            assertEquals(ContextCompactor.SHAKEN_TOOL_RESULT, work.messages[2].content)
            val expected = (
                ContextCompactor.estimateTextTokens(systemPrompt) +
                    ContextCompactor.estimateTokens(work.messages, work.digest)
                ).toLong()
            assertEquals(expected, work.lastPromptTokens)
            assertTrue(work.lastPromptTokens < threshold)
            val loaded = fixture.context.load()
            assertEquals(expected, loaded.lastPromptTokens)
            assertEquals(6, loaded.messages.size)
            assertNull(loaded.digest)
        } finally {
            fixture.close()
        }
    }

    @Test
    fun digestReplacementUsesSummaryPersistsEstimateAndExtractsOnlyRemovedGroups() = runTest {
        val fixture = DirectorEngineFixture()
        try {
            val buffer = DirectorContextBuffer(fixture.chat, fixture.context, { 100L })
            val oldHuge = ModelMessage(
                localId = "old-user",
                role = "user",
                content = "a".repeat(500_000),
            )
            val recentUser = ModelMessage(localId = "recent-user", role = "user", content = "recent question")
            val recentAnswer = ModelMessage(localId = "recent-answer", role = "assistant", content = "recent answer")
            val work = WorkingContext(
                mutableListOf(oldHuge, recentUser, recentAnswer),
                digest = "OLD_DIGEST",
                lastPromptTokens = 0L,
            )
            var seenEarlier: List<ModelMessage> = emptyList()
            var seenDigest = ""
            var extracted: List<ModelMessage>? = null
            val changed = buffer.maybeCompact(
                work = work,
                agentSettings = settings,
                systemPrompt = systemPrompt,
                summarizer = ContextSummarizer { earlier, previous ->
                    seenEarlier = earlier
                    seenDigest = previous
                    "FRESH_SUMMARY"
                },
            ) { removed -> extracted = removed }

            assertTrue(changed)
            assertEquals("OLD_DIGEST", seenDigest)
            assertEquals(listOf("old-user"), seenEarlier.map { it.localId })
            assertEquals("FRESH_SUMMARY", work.digest)
            assertEquals(listOf("recent-user", "recent-answer"), work.messages.map { it.localId })
            assertEquals("extraction receives exactly the removed old window", listOf("old-user"), extracted?.map { it.localId })
            val expected = (
                ContextCompactor.estimateTextTokens(systemPrompt) +
                    ContextCompactor.estimateTokens(work.messages, work.digest)
                ).toLong()
            assertEquals(expected, work.lastPromptTokens)
            assertTrue(work.lastPromptTokens < threshold)
            val loaded = fixture.context.load()
            assertEquals("FRESH_SUMMARY", loaded.digest)
            assertEquals(expected, loaded.lastPromptTokens)
            assertEquals(listOf("recent-user", "recent-answer"), loaded.messages.map { it.localId })
        } finally {
            fixture.close()
        }
    }

    @Test
    fun digestReplacementFallsBackToLocalDigestWhenSummarizerReturnsNull() = runTest {
        val fixture = DirectorEngineFixture()
        try {
            val buffer = DirectorContextBuffer(fixture.chat, fixture.context, { 100L })
            val oldHuge = ModelMessage(role = "user", content = "a".repeat(500_000))
            val recentUser = ModelMessage(role = "user", content = "recent question")
            val recentAnswer = ModelMessage(role = "assistant", content = "recent answer")
            val work = WorkingContext(
                mutableListOf(oldHuge, recentUser, recentAnswer),
                digest = "OLD_DIGEST",
                lastPromptTokens = 0L,
            )
            var extracted: List<ModelMessage>? = null
            val changed = buffer.maybeCompact(
                work = work,
                agentSettings = settings,
                systemPrompt = systemPrompt,
                summarizer = ContextSummarizer { _, _ -> null },
            ) { removed -> extracted = removed }

            assertTrue(changed)
            assertTrue(work.digest!!.startsWith("Deterministic context digest"))
            assertTrue(work.digest!!.contains("OLD_DIGEST"))
            assertEquals(listOf(recentUser, recentAnswer), work.messages)
            assertEquals(listOf(oldHuge), extracted)
            val loaded = fixture.context.load()
            assertEquals(work.digest, loaded.digest)
            assertEquals(work.lastPromptTokens, loaded.lastPromptTokens)
        } finally {
            fixture.close()
        }
    }
}
