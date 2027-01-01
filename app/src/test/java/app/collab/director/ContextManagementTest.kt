package app.collab.director

import app.collab.data.ContextStore
import app.collab.db.ContextCheckpointEntity
import app.collab.db.ContextDao
import app.collab.db.ContextEventEntity
import app.collab.db.TransactionRunner
import app.collab.model.ModelMessage
import app.collab.model.ModelToolCall
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ContextManagementTest {
    @Test
    fun repairDropsOrphansAndCompletesUnansweredToolCalls() {
        val callA = ModelToolCall("call_a", "project_read", "{}")
        val callB = ModelToolCall("call_b", "project_list", "{}")
        val assistant = ModelMessage(
            localId = "assistant:1",
            role = "assistant",
            toolCalls = listOf(callA, callB),
            content = null,
        )
        val messages = listOf(
            ModelMessage(role = "tool", content = "orphan", toolCallId = "nope"),
            ModelMessage(role = "user", content = "go"),
            assistant,
            ModelMessage(role = "tool", content = "ok", toolCallId = "call_a", name = "project_read"),
            ModelMessage(role = "tool", content = "duplicate", toolCallId = "call_a"),
            ModelMessage(role = "tool", content = "unknown", toolCallId = "call_x"),
            ModelMessage(role = "assistant", content = "done"),
        )
        val result = ContextRepair.repair(messages)
        assertTrue(result.changed)
        assertEquals(1, result.repairedToolCalls)
        assertTrue(result.droppedOrphans >= 3)
        assertEquals(5, result.messages.size)
        assertEquals("user", result.messages[0].role)
        assertEquals("assistant", result.messages[1].role)
        assertEquals("call_a", result.messages[2].toolCallId)
        assertEquals("ok", result.messages[2].content)
        assertEquals("call_b", result.messages[3].toolCallId)
        assertEquals(ContextRepair.CANCELLED_TOOL_RESULT, result.messages[3].content)
        assertEquals("done", result.messages[4].content)

        val repairedAgain = ContextRepair.repair(result.messages)
        assertFalse(repairedAgain.changed)
        assertEquals(result.messages, repairedAgain.messages)
    }

    @Test
    fun repairNormalizesBlankAndDuplicateToolCallIds() {
        val assistant = ModelMessage(
            localId = "a",
            role = "assistant",
            toolCalls = listOf(
                ModelToolCall("", "todo", "{}"),
                ModelToolCall("dup", "todo", "{}"),
                ModelToolCall("dup", "todo", "{}"),
            ),
        )
        val result = ContextRepair.repair(listOf(assistant))
        val calls = result.messages.first().toolCalls
        assertEquals(3, calls.map { it.id }.toSet().size)
        assertTrue(calls.all { it.id.isNotBlank() })
        assertEquals(3, result.repairedToolCalls)
    }

    @Test
    fun tokenEstimateWeightsCjkHigherThanAsciiAndKeepsMessageOverhead() = runTest {
        assertEquals(0, ContextCompactor.estimateTextTokens(null))
        assertEquals(0, ContextCompactor.estimateTextTokens(""))
        assertEquals(100, ContextCompactor.estimateTextTokens("a".repeat(400)))
        assertEquals(300, ContextCompactor.estimateTextTokens("中".repeat(400)))
        assertTrue(
            "Chinese must estimate far above the old chars/4 rule",
            ContextCompactor.estimateTextTokens("中".repeat(400)) >
                3 * ContextCompactor.estimateTextTokens("a".repeat(300)),
        )
        assertEquals(4, ContextCompactor.estimateTextTokens("中文测试abcd"))
        assertEquals(3, ContextCompactor.estimateTextTokens("，。！"))
        val chinese = ModelMessage(role = "user", content = "中".repeat(100))
        assertEquals(4 + 75, ContextCompactor.estimateMessageTokens(chinese))
        val ascii = ModelMessage(role = "user", content = "a".repeat(100))
        assertEquals(4 + 25, ContextCompactor.estimateMessageTokens(ascii))
        val call = ModelToolCall("c1", "task", """{"action":"status"}""")
        val withCall = ModelMessage(role = "assistant", toolCalls = listOf(call))
        assertTrue(ContextCompactor.estimateMessageTokens(withCall) > 4)
    }

    @Test
    fun compactionShakesOldReadOnlyResultsBeforeDigesting() = runTest {
        assertTrue("agent" in ContextCompactor.READ_ONLY_TOOL_NAMES)
        assertTrue("task" in ContextCompactor.READ_ONLY_TOOL_NAMES)
        assertTrue("project" in ContextCompactor.READ_ONLY_TOOL_NAMES)
        val oldRead = ModelMessage(
            localId = "a1",
            role = "assistant",
            toolCalls = listOf(ModelToolCall("c1", "project", """{"action":"read"}""")),
        )
        val messages = listOf(
            ModelMessage(role = "user", content = "old question"),
            oldRead,
            ModelMessage(role = "tool", content = "x".repeat(4000), toolCallId = "c1", name = "project"),
            ModelMessage(role = "assistant", content = "old answer"),
            ModelMessage(role = "user", content = "recent question"),
            ModelMessage(role = "assistant", content = "recent answer"),
        )
        val threshold = 300
        val result = ContextCompactor.compact(messages, threshold)
        assertTrue(result.changed)
        assertEquals(1, result.shakenResults)
        assertEquals(0, result.digestedGroups)
        assertNull(result.digest)
        assertEquals(messages.size, result.messages.size)
        assertEquals(ContextCompactor.SHAKEN_TOOL_RESULT, result.messages[2].content)
        assertTrue(ContextCompactor.estimateTokens(result.messages) <= threshold)
        assertTrue(
            "shaking-only compaction keeps every message group; nothing is extracted from it",
            result.compactedMessages.isEmpty(),
        )
        // Non-read-only batches keep their content unless the whole old prefix is digested.
        val writeMessages = listOf(
            ModelMessage(role = "user", content = "old question"),
            ModelMessage(
                role = "assistant",
                toolCalls = listOf(ModelToolCall("w1", "non_read_only_tool", "{}")),
            ),
            ModelMessage(
                role = "tool",
                content = "y".repeat(4000),
                toolCallId = "w1",
                name = "non_read_only_tool",
            ),
            ModelMessage(role = "assistant", content = "old answer"),
            ModelMessage(role = "user", content = "recent"),
            ModelMessage(role = "assistant", content = "recent answer"),
        )
        val writeResult = ContextCompactor.compact(writeMessages, threshold)
        assertTrue(writeResult.digestedGroups > 0)
        assertNotNull(writeResult.digest)
        assertEquals(0, writeResult.shakenResults)
        assertTrue(
            "digest replacement reports exactly the old window it removed",
            writeResult.compactedMessages.isNotEmpty() &&
                writeResult.compactedMessages.none { it.content == "recent question" },
        )
    }

    @Test
    fun digestReplacementUsesSummarizerAndFallsBackToLocalDigest() = runTest {
        val messages = listOf(
            ModelMessage(role = "user", content = "old question"),
            ModelMessage(
                role = "assistant",
                toolCalls = listOf(ModelToolCall("w1", "non_read_only_tool", "{}")),
            ),
            ModelMessage(
                role = "tool",
                content = "y".repeat(4000),
                toolCallId = "w1",
                name = "non_read_only_tool",
            ),
            ModelMessage(role = "assistant", content = "old answer"),
            ModelMessage(role = "user", content = "recent"),
            ModelMessage(role = "assistant", content = "recent answer"),
        )
        var calls = 0
        var seenEarlier: List<ModelMessage> = emptyList()
        var seenDigest = "unset"
        val summary = ContextSummarizer { earlier, previous ->
            calls++
            seenEarlier = earlier
            seenDigest = previous
            "LLM_SUMMARY old=${earlier.size}"
        }
        val result = ContextCompactor.compact(messages, 300, "OLD_DIGEST", summary)
        assertEquals(1, calls)
        assertEquals("OLD_DIGEST", seenDigest)
        assertTrue("old prefix excludes the kept suffix", seenEarlier.none { it.content == "recent" })
        assertEquals("LLM_SUMMARY old=${seenEarlier.size}", result.digest)
        assertTrue(result.changed && result.digestedGroups > 0)

        val fallback = ContextCompactor.compact(messages, 300, "OLD_DIGEST") { _, _ -> null }
        assertTrue(fallback.digest!!.startsWith("Deterministic context digest"))
        assertTrue(fallback.digest!!.contains("OLD_DIGEST"))
    }

    @Test
    fun deterministicDigestKeepsRecentAndNeverSplitsToolCallBatches() = runTest {
        val oldFiller = ModelMessage(role = "user", content = "old ".repeat(3000))
        val batch = listOf(
            ModelMessage(
                localId = "assistant:2",
                role = "assistant",
                toolCalls = listOf(ModelToolCall("write_1", "task", """{"id":"d1"}""")),
            ),
            ModelMessage(
                role = "tool",
                content = "z".repeat(4000),
                toolCallId = "write_1",
                name = "task",
            ),
        )
        val tail = listOf(
            ModelMessage(role = "user", content = "tail question"),
            ModelMessage(role = "assistant", content = "tail answer"),
        )
        val messages = listOf(oldFiller) + batch + tail
        val threshold = 2500
        val first = ContextCompactor.compact(messages, threshold)
        val second = ContextCompactor.compact(messages, threshold)
        assertTrue(first.changed)
        assertNotNull(first.digest)
        assertTrue(first.digestedGroups >= 1)
        assertEquals(first.digest, second.digest)
        assertEquals(first.messages, second.messages)
        assertTrue(first.digest!!.startsWith("Deterministic context digest"))
        assertTrue(first.digest!!.contains("user:"))
        // The kept suffix starts at the tool batch boundary, not inside it.
        assertEquals(batch + tail, first.messages)
        assertTrue("Digest must be locally generated and bounded", first.digest!!.length <= 16_500)
        assertTrue(ContextCompactor.estimateTokens(first.messages, first.digest) <= threshold)

        val under = ContextCompactor.compact(tail, threshold)
        assertFalse(under.changed)
        assertEquals(tail, under.messages)
    }

    @Test
    fun digestBoundaryDropsWholeOldBatchAndCarriesPreviousDigest() = runTest {
        val oldBatch = listOf(
            ModelMessage(
                role = "assistant",
                toolCalls = listOf(ModelToolCall("w1", "task", "{}")),
            ),
            ModelMessage(role = "tool", content = "q".repeat(4000), toolCallId = "w1", name = "task"),
        )
        val tail = listOf(
            ModelMessage(role = "user", content = "recent user"),
            ModelMessage(role = "assistant", content = "recent answer"),
        )
        val result = ContextCompactor.compact(
            messages = oldBatch + tail,
            thresholdTokens = 500,
            previousDigest = "previous compact summary",
        )
        assertNotNull(result.digest)
        assertTrue(result.digest!!.contains("previous compact summary"))
        assertEquals(tail, result.messages)
        assertTrue(result.messages.none { it.role == "tool" })
        assertEquals("only the removed old batch is reported", oldBatch, result.compactedMessages)
    }

    @Test
    fun shakingOnlySkipsSummarizerAndDigestSummaryUsesNeutralWireLabel() = runTest {
        val oldRead = ModelMessage(
            role = "assistant",
            toolCalls = listOf(ModelToolCall("c1", "project", """{"action":"read"}""")),
        )
        val shakeOnly = listOf(
            ModelMessage(role = "user", content = "old question"),
            oldRead,
            ModelMessage(role = "tool", content = "x".repeat(4000), toolCallId = "c1", name = "project"),
            ModelMessage(role = "assistant", content = "old answer"),
            ModelMessage(role = "user", content = "recent"),
            ModelMessage(role = "assistant", content = "recent answer"),
        )
        var calls = 0
        val result = ContextCompactor.compact(shakeOnly, 300) { _, _ ->
            calls++
            "SHOULD_NOT_BE_CALLED"
        }
        assertEquals("shaking-only compaction must not invoke the summarizer", 0, calls)
        assertEquals(0, result.digestedGroups)
        assertTrue(result.compactedMessages.isEmpty())

        val wire = ModelMessageCodec.systemContent("SYSTEM", "SUMMARY")
        assertTrue(wire.contains("[Context summary]"))
        assertFalse(wire.contains("Deterministic local context digest"))
    }

    @Test
    fun contextStorePersistsTailRepairsAndClearsWithoutVisibleTimeline() = runTest {
        val dao = FakeContextDao()
        val store = ContextStore(dao, InlineRunner, clock = { 1000L })
        assertTrue(store.append(ModelMessage(role = "user", localId = "u1", content = "hi")))
        assertTrue(store.load().messages.any { it.localId == "u1" })
        assertFalse("duplicate localId must be ignored", store.append(ModelMessage(role = "user", localId = "u1", content = "hi again")))

        val assistant = ModelMessage(
            role = "assistant",
            localId = "a1",
            toolCalls = listOf(
                ModelToolCall("c1", "project_read", "{}"),
                ModelToolCall("c2", "project_list", "{}"),
            ),
        )
        store.append(assistant)
        store.append(ModelMessage(role = "tool", localId = "t1", content = "ok", toolCallId = "c1", name = "project_read"))

        val repaired = store.loadRepairedAndPersist()
        assertEquals(4, repaired.messages.size)
        val synthetic = repaired.messages.last()
        assertEquals("c2", synthetic.toolCallId)
        assertEquals(ContextRepair.CANCELLED_TOOL_RESULT, synthetic.content)
        // Repair persisted a checkpoint and cleared the tail.
        assertEquals(0, dao.getEvents().size)
        assertNotNull(dao.getCheckpoint())

        store.updatePromptTokens(456)
        assertEquals(456L, store.load().lastPromptTokens)

        store.clear()
        assertEquals(emptyList<ModelMessage>(), store.load().messages)
        assertNull(store.load().digest)
        assertEquals(0L, store.load().lastPromptTokens)
        assertEquals(0, dao.getEvents().size)
    }

    @Test
    fun contextStoreSurvivesProcessDeathWithCheckpointPlusTailAndBoundedRecovery() = runTest {
        val dao = FakeContextDao()
        val store = ContextStore(dao, InlineRunner, clock = { 42L })
        store.saveCheckpoint(
            messages = listOf(ModelMessage(role = "user", localId = "saved", content = "checkpoint")),
            digest = "digest",
            lastPromptTokens = 77,
        )
        store.append(ModelMessage(role = "assistant", localId = "tail", content = "tail answer"))
        val reopened = ContextStore(dao, InlineRunner, clock = { 43L })
        val loaded = reopened.load()
        assertEquals(listOf("saved", "tail"), loaded.messages.map { it.localId })
        assertEquals("digest", loaded.digest)
        assertEquals(77L, loaded.lastPromptTokens)
        assertTrue(loaded.eventCount == 1)
    }

    private object InlineRunner : TransactionRunner {
        override suspend fun <T> run(block: suspend () -> T): T = block()
    }

    private class FakeContextDao : ContextDao {
        private var checkpoint: ContextCheckpointEntity? = null
        private val events = mutableListOf<ContextEventEntity>()
        private var nextSeq = 1L

        override suspend fun getCheckpoint(): ContextCheckpointEntity? = checkpoint

        override suspend fun putCheckpoint(checkpoint: ContextCheckpointEntity) {
            this.checkpoint = checkpoint
        }

        override suspend fun getEvents(): List<ContextEventEntity> =
            events.sortedBy { it.seq }

        override suspend fun insertEvent(event: ContextEventEntity): Long {
            if (event.localId != null && events.any { it.localId == event.localId }) return -1L
            val stored = event.copy(seq = nextSeq++)
            events += stored
            return stored.seq
        }

        override suspend fun deleteEventsUpTo(seq: Long) {
            events.removeAll { it.seq <= seq }
        }

        override suspend fun deleteAllEvents() {
            events.clear()
        }
    }
}
