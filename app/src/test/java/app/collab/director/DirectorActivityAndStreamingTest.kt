package app.collab.director

import app.collab.FakeContextStoreDao
import app.collab.FakeNodeDataStore
import app.collab.FakeNodeGateway
import app.collab.FakePendingPromptDao
import app.collab.FakeSettingsDao
import app.collab.FakeTimelineDao
import app.collab.FakeTodoDao
import app.collab.FakeTriggerDao
import app.collab.InlineTestRunner
import app.collab.data.ChatStore
import app.collab.data.ContextStore
import app.collab.data.SettingsStore
import app.collab.data.TodoStore
import app.collab.data.WorkerSummaryStore
import app.collab.model.ModelCompletion
import app.collab.model.ModelDelta
import app.collab.model.ModelToolCall
import app.collab.model.TokenUsage
import app.collab.model.ToolSpec
import app.collab.net.DirectorGateway
import app.collab.storage.JvmAesGcmCipher
import app.collab.storage.SecretBox
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger
import javax.crypto.KeyGenerator
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.JsonArray
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Director activity is one uninterrupted state: a pending trigger, a running round, a tool
 * execution and the handoff to the next queued trigger all keep `active` true, and streamed text
 * is published incrementally while reasoning stays inside the encrypted context.
 */
class DirectorActivityAndStreamingTest {
    @Test
    fun directorStaysActiveThroughToolRoundsAndQueuedTriggerHandoff() = runBlocking {
        val fixture = ActivityFixture()
        try {
            val kimi = GatedScriptedKimiGateway(
                listOf(
                    toolRoundCompletion(0),
                    finalCompletion("Answer A"),
                    finalCompletion("Answer B"),
                ),
            )
            val engine = fixture.engine(kimi)
            val promptA = ChatStore.newPromptId()
            val promptB = ChatStore.newPromptId()
            fixture.chat.appendUserPrompt(promptA, "Audit the document index")
            fixture.chat.appendUserPrompt(promptB, "Summarize the result")

            engine.enqueuePrompt(promptA)
            withTimeout(5_000) { kimi.started[0].await() }
            assertTrue("running during the first model call", engine.state.value.active)
            assertEquals(1, engine.state.value.pendingTriggers)

            // The tool call executes between model rounds; activity never drops there.
            kimi.release[0].complete(Unit)
            withTimeout(5_000) { kimi.started[1].await() }
            assertTrue("active across tool execution", engine.state.value.active)
            assertTrue("running for the whole trigger", engine.state.value.running)

            engine.enqueuePrompt(promptB)
            assertEquals(2, engine.state.value.pendingTriggers)
            assertTrue(engine.state.value.active)

            // Finishing prompt A hands straight over to queued prompt B: sample every millisecond
            // across the handoff and require that the Director is never observed idle.
            kimi.release[1].complete(Unit)
            withTimeout(5_000) {
                while (!kimi.started[2].isCompleted) {
                    assertTrue("no idle gap between queued triggers", engine.state.value.active)
                    assertTrue(
                        "a queued trigger must stay counted during the handoff",
                        engine.state.value.pendingTriggers >= 1,
                    )
                    delay(1)
                }
            }
            assertTrue(engine.state.value.active)

            kimi.release[2].complete(Unit)
            awaitQuiet(engine, fixture, promptB)
            assertFalse(engine.state.value.active)
            assertEquals(0, engine.state.value.pendingTriggers)
            assertEquals("", engine.state.value.streamingText)
        } finally {
            fixture.close()
        }
    }

    @Test
    fun streamingTextIsPublishedIncrementallyAndReasoningNeverReachesTheUi() = runBlocking {
        val fixture = ActivityFixture()
        try {
            val chunks = listOf("Checking ", "the document ", "index now.")
            val reasoning = "Private thought process that must stay hidden."
            val kimi = DeltaKimiGateway(chunks = chunks, reasoning = reasoning)
            val engine = fixture.engine(kimi)
            val observed = CopyOnWriteArrayList<String>()
            val collector = fixture.scope.launch {
                engine.state.collect { observed += it.streamingText }
            }
            val promptId = ChatStore.newPromptId()
            fixture.chat.appendUserPrompt(promptId, "Audit the document index")
            engine.enqueuePrompt(promptId)
            awaitQuiet(engine, fixture, promptId)
            collector.cancel()

            val distinctPrefixes = observed
                .filter { it.isNotEmpty() }
                .distinct()
            assertTrue(
                "streaming must be published incrementally, saw $distinctPrefixes",
                distinctPrefixes.size >= 2,
            )
            // Every observed value is a strict prefix of the final answer, growing monotonically.
            for (value in distinctPrefixes) {
                assertTrue("unexpected streamed text: $value", chunks.joinToString("").startsWith(value))
            }
            assertEquals(chunks.joinToString(""), distinctPrefixes.last())
            assertTrue(
                "reasoning must never be published as streamed text",
                observed.none { it.contains(reasoning) },
            )

            // The visible timeline row keeps the answer and never the reasoning.
            val assistantRow = fixture.chat.timeline().single { it.role == ChatStore.ROLE_ASSISTANT }
            assertEquals(chunks.joinToString(""), assistantRow.content)
            assertNull("visible timeline must not persist reasoning", assistantRow.reasoning)

            // Internal replay context still carries the reasoning for the next Kimi request.
            val contextAssistant = fixture.context.load().messages.single {
                it.role == "assistant" && it.localId == "assistant:$promptId:0"
            }
            assertEquals(reasoning, contextAssistant.reasoningContent)
        } finally {
            fixture.close()
        }
    }

    @Test
    fun thinkingRespondingAndToolPhasesStayOnTheCurrentAssistantRound() = runBlocking {
        val fixture = ActivityFixture()
        try {
            val kimi = PhaseKimiGateway()
            val engine = fixture.engine(kimi)
            val promptId = ChatStore.newPromptId()
            fixture.chat.appendUserPrompt(promptId, "Check the task list")
            engine.enqueuePrompt(promptId)

            withTimeout(5_000) { kimi.streamStarted.await() }
            assertEquals(DirectorPhase.THINKING, engine.state.value.phase)
            assertEquals("assistant:$promptId:0", engine.state.value.activeAssistantId)

            kimi.emitContent.complete(Unit)
            withTimeout(5_000) {
                while (engine.state.value.streamingText != "Partial") delay(5)
            }
            assertEquals(DirectorPhase.RESPONDING, engine.state.value.phase)
            assertEquals("assistant:$promptId:0", engine.state.value.activeAssistantId)

            kimi.finishFirstRound.complete(Unit)
            withTimeout(5_000) { kimi.toolStarted.await() }
            assertEquals(DirectorPhase.TOOL_CALLING, engine.state.value.phase)
            assertEquals("assistant:$promptId:0", engine.state.value.activeAssistantId)

            kimi.releaseTool.complete(Unit)
            awaitQuiet(engine, fixture, promptId)
            assertFalse(engine.state.value.active)
            assertEquals(null, engine.state.value.activeAssistantId)
            assertEquals(2, kimi.streamCalls.get())
        } finally {
            fixture.close()
        }
    }

    @Test
    fun replacementPromptJoinsCancellationBeforeLatestResponseStarts() = runBlocking {
        val fixture = ActivityFixture()
        try {
            val kimi = GatedScriptedKimiGateway(
                listOf(finalCompletion("Old answer"), finalCompletion("Latest answer")),
            )
            val engine = fixture.engine(kimi)
            val oldPrompt = ChatStore.newPromptId()
            val queuedPrompt = ChatStore.newPromptId()
            val latestPrompt = ChatStore.newPromptId()
            fixture.chat.appendUserPrompt(oldPrompt, "Old request")
            engine.enqueuePrompt(oldPrompt)
            withTimeout(5_000) { kimi.started[0].await() }
            fixture.chat.appendUserPrompt(queuedPrompt, "Queued request")
            engine.enqueuePrompt(queuedPrompt)

            // This is the AppContainer interrupt sequence: invalidate queued rows, join the active
            // cleanup, insert the new user message, then enqueue only the latest live prompt.
            fixture.chat.listActivePrompts().forEach { fixture.chat.markPromptCancelled(it.id) }
            engine.interruptCurrent()
            fixture.chat.appendUserPrompt(latestPrompt, "Latest request")
            engine.enqueuePrompt(latestPrompt)

            withTimeout(5_000) { kimi.started[1].await() }
            kimi.release[1].complete(Unit)
            awaitQuiet(engine, fixture, latestPrompt)
            kimi.release[0].complete(Unit)

            assertEquals(ChatStore.PROMPT_CANCELLED, fixture.chat.getPrompt(oldPrompt)?.status)
            assertEquals(ChatStore.PROMPT_CANCELLED, fixture.chat.getPrompt(queuedPrompt)?.status)
            assertEquals(ChatStore.PROMPT_DONE, fixture.chat.getPrompt(latestPrompt)?.status)
            val timeline = fixture.chat.timeline()
            assertTrue(timeline.any { it.role == "user" && it.content == "Old request" })
            assertTrue(timeline.any { it.role == "user" && it.content == "Latest request" })
            assertEquals("superseded queued prompt must not call Kimi", 2, kimi.callCount())
            assertTrue(timeline.none { it.content == "Old answer" })
            assertEquals(1, timeline.count { it.content == "Latest answer" })
            assertTrue(timeline.none { it.status == ChatStore.STATUS_ERROR })
        } finally {
            fixture.close()
        }
    }
}

private class PhaseKimiGateway : DirectorGateway {
    val streamStarted = CompletableDeferred<Unit>()
    val emitContent = CompletableDeferred<Unit>()
    val finishFirstRound = CompletableDeferred<Unit>()
    val toolStarted = CompletableDeferred<Unit>()
    val releaseTool = CompletableDeferred<Unit>()
    val streamCalls = AtomicInteger(0)

    override suspend fun streamChat(
        providerId: String,
        modelId: String,
        apiKey: String,
        sessionId: String,
        messages: JsonArray,
        tools: List<ToolSpec>,
        reasoningEffort: String,
        onDelta: (ModelDelta) -> Unit,
    ): ModelCompletion {
        maintenanceCompletion(messages)?.let { return it }
        return when (streamCalls.getAndIncrement()) {
            0 -> {
                streamStarted.complete(Unit)
                emitContent.await()
                onDelta(ModelDelta(content = "Partial"))
                finishFirstRound.await()
                ModelCompletion(
                    content = "Partial",
                    reasoning = "Use web search",
                    toolCalls = listOf(
                        ModelToolCall("phase_tool", "web", """{"action":"search","query":"phase"}"""),
                    ),
                    usage = null,
                    finishReason = "tool_calls",
                )
            }
            else -> {
                onDelta(ModelDelta(content = "Latest answer"))
                finalCompletion("Latest answer")
            }
        }
    }

    override suspend fun webSearch(
        providerId: String,
        apiKey: String,
        query: String,
        count: Int,
        needContent: Boolean,
    ): String {
        toolStarted.complete(Unit)
        releaseTool.await()
        return """{"search_results":[]}"""
    }

    override suspend fun fetch(providerId: String, apiKey: String, url: String): String = """{"content":""}"""
    override suspend fun testApiKey(providerId: String, apiKey: String, sessionId: String) = Unit
}

private suspend fun awaitQuiet(
    engine: DirectorEngine,
    fixture: ActivityFixture,
    promptId: String,
) {
    withTimeout(10_000) {
        while (
            fixture.pendingDao.getById(promptId)?.status != ChatStore.PROMPT_DONE ||
            engine.state.value.running ||
            engine.state.value.pendingTriggers > 0
        ) {
            delay(5)
        }
    }
    delay(50)
}

private fun toolRoundCompletion(round: Int): ModelCompletion = ModelCompletion(
    content = null,
    reasoning = "Round $round: listing the document index.",
    toolCalls = listOf(
        ModelToolCall(id = "call_$round", name = "todo", arguments = """{"action":"list"}"""),
    ),
    usage = TokenUsage(promptTokens = 100 + round, completionTokens = 10, totalTokens = 110 + round),
    finishReason = "tool_calls",
)

private fun finalCompletion(content: String): ModelCompletion = ModelCompletion(
    content = content,
    reasoning = null,
    toolCalls = emptyList(),
    usage = TokenUsage(promptTokens = 200, completionTokens = 12, totalTokens = 212),
    finishReason = "stop",
)

/** Shared stores with a fixed clock so timeline ids stay deterministic. */
private class ActivityFixture {
    val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    val timelineDao = FakeTimelineDao()
    val pendingDao = FakePendingPromptDao()
    val triggerDao = FakeTriggerDao()
    val contextDao = FakeContextStoreDao()
    val chat = ChatStore(timelineDao, pendingDao, triggerDao, InlineTestRunner) { 100L }
    val context = ContextStore(contextDao, InlineTestRunner) { 100L }
    val settings = SettingsStore(
        FakeSettingsDao(),
        SecretBox(JvmAesGcmCipher(KeyGenerator.getInstance("AES").apply { init(256) }.generateKey())),
    )

    init {
        runBlocking { settings.saveApiKey("director-test-key") }
    }

    fun engine(kimi: DirectorGateway): DirectorEngine {
        val tools = DirectorTools(
            todos = TodoStore(FakeTodoDao()) { 100L },
            settings = settings,
            memory = testMemoryStore(settings, { 100L }),
            cache = FakeNodeDataStore(paired = null),
                workers = WorkerSummaryStore(),
            gateway = FakeNodeGateway(),
            directorGateway = kimi,
            chat = chat,
            clock = { 100L },
        )
        return DirectorEngine(
            scope = scope,
            chat = chat,
            contextStore = context,
            settings = settings,
            tools = tools,
            gateway = kimi,
            clock = { 100L },
        )
    }

    fun close() {
        scope.cancel()
    }
}

/** Scripted gateway that blocks on an explicit release per model call. */
private class GatedScriptedKimiGateway(
    private val script: List<ModelCompletion>,
) : DirectorGateway {
    val started: List<CompletableDeferred<Unit>> = script.indices.map { CompletableDeferred() }
    val release: List<CompletableDeferred<Unit>> = script.indices.map { CompletableDeferred() }
    private val call = AtomicInteger(0)

    fun callCount(): Int = call.get()

    override suspend fun streamChat(
        providerId: String,
        modelId: String,
        apiKey: String,
        sessionId: String,
        messages: JsonArray,
        tools: List<ToolSpec>,
        reasoningEffort: String,
        onDelta: (ModelDelta) -> Unit,
    ): ModelCompletion {
        maintenanceCompletion(messages)?.let { return it }
        val index = call.getAndIncrement()
        started[index].complete(Unit)
        release[index].await()
        return script[index]
    }

    override suspend fun webSearch(
        providerId: String,
        apiKey: String,
        query: String,
        count: Int,
        needContent: Boolean,
    ): String = """{"search_results":[]}"""

    override suspend fun fetch(providerId: String, apiKey: String, url: String): String = """{"content":""}"""

    override suspend fun testApiKey(providerId: String, apiKey: String, sessionId: String) = Unit
}

/** Emits reasoning first, then content chunks spaced wider than the coalescing window. */
private class DeltaKimiGateway(
    private val chunks: List<String>,
    private val reasoning: String,
) : DirectorGateway {
    override suspend fun streamChat(
        providerId: String,
        modelId: String,
        apiKey: String,
        sessionId: String,
        messages: JsonArray,
        tools: List<ToolSpec>,
        reasoningEffort: String,
        onDelta: (ModelDelta) -> Unit,
    ): ModelCompletion {
        maintenanceCompletion(messages)?.let { return it }
        onDelta(ModelDelta(reasoning = reasoning))
        for (chunk in chunks) {
            delay(DirectorEngine.STREAM_COALESCE_MS + 30)
            onDelta(ModelDelta(content = chunk))
        }
        return ModelCompletion(
            content = chunks.joinToString(""),
            reasoning = reasoning,
            toolCalls = emptyList(),
            usage = TokenUsage(promptTokens = 120, completionTokens = 20, totalTokens = 140),
            finishReason = "stop",
        )
    }

    override suspend fun webSearch(
        providerId: String,
        apiKey: String,
        query: String,
        count: Int,
        needContent: Boolean,
    ): String = """{"search_results":[]}"""

    override suspend fun fetch(providerId: String, apiKey: String, url: String): String = """{"content":""}"""

    override suspend fun testApiKey(providerId: String, apiKey: String, sessionId: String) = Unit
}
