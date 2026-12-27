package app.collab.director

import app.collab.FakePendingPromptDao
import app.collab.FakeNodeDataStore
import app.collab.FakeNodeGateway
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
import app.collab.db.ContextCheckpointEntity
import app.collab.db.ContextDao
import app.collab.db.ContextEventEntity
import app.collab.db.DirectorTriggerDao
import app.collab.db.DirectorTriggerEntity
import app.collab.db.PendingPromptDao
import app.collab.db.PendingPromptEntity
import app.collab.db.SettingEntity
import app.collab.db.TimelineDao
import app.collab.db.TimelineMessageEntity
import app.collab.model.AgentSettings
import app.collab.model.DEFAULT_AGENT_PROMPT
import app.collab.model.ModelCompletion
import app.collab.model.ModelDelta
import app.collab.model.ModelMessage
import app.collab.model.ModelToolCall
import app.collab.model.PairedNode
import app.collab.model.TokenUsage
import app.collab.model.ToolSpec
import app.collab.model.WorkerSummary
import app.collab.net.DirectorGateway
import app.collab.storage.JvmAesGcmCipher
import app.collab.storage.SecretBox
import java.util.concurrent.atomic.AtomicInteger
import javax.crypto.KeyGenerator
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test


internal suspend fun awaitPromptDone(
    engine: DirectorEngine,
    fixture: DirectorEngineFixture,
    promptId: String,
) {
    withTimeout(30_000) {
        while (
            fixture.pendingDao.getById(promptId)?.status != ChatStore.PROMPT_DONE ||
            engine.state.value.running ||
            engine.state.value.pendingTriggers > 0
        ) {
            delay(10)
        }
    }
}

/** One scripted read-only tool round that advances the Director to the next model call. */
internal fun directorRoundsToolCompletion(round: Int): ModelCompletion = ModelCompletion(
    content = null,
    reasoning = "Round $round: reviewing the to-do list.",
    toolCalls = listOf(
        ModelToolCall(
            id = "call_$round",
            name = "todo",
            arguments = """{"action":"list"}""",
        ),
    ),
    usage = TokenUsage(
        promptTokens = 100 + round,
        completionTokens = 10,
        totalTokens = 110 + round,
    ),
    finishReason = "tool_calls",
)

/**
 * Shared stores for DirectorEngine round-budget tests. [engine] and [engineIn] keep the production
 * round parameters so the tests exercise the shipped defaults.
 */
internal class DirectorEngineFixture {
    val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    val pendingDao = FakePendingPromptDao()
    val triggerDao = FakeTriggerDao()
    val contextDao = EngineFakeContextDao()
    val chat = ChatStore(FakeTimelineDao(), pendingDao, triggerDao, InlineTestRunner) { 100L }
    val context = ContextStore(contextDao, InlineTestRunner) { 100L }
    val settings = SettingsStore(
        FakeSettingsDao(),
        SecretBox(JvmAesGcmCipher(KeyGenerator.getInstance("AES").apply { init(256) }.generateKey())),
    )

    fun tools(kimi: DirectorGateway): DirectorTools = DirectorTools(
        todos = TodoStore(FakeTodoDao()) { 100L },
        settings = settings,
        cache = FakeNodeDataStore(paired = null),
                workers = WorkerSummaryStore(),
        gateway = FakeNodeGateway(),
        directorGateway = kimi,
        chat = chat,
        clock = { 100L },
    )

    fun engine(kimi: DirectorGateway, tools: DirectorTools): DirectorEngine =
        engineIn(scope, kimi, tools)

    fun engineIn(scope: CoroutineScope, kimi: DirectorGateway, tools: DirectorTools): DirectorEngine =
        DirectorEngine(
            scope = scope,
            chat = chat,
            contextStore = context,
            settings = settings,
            tools = tools,
            gateway = kimi,
            clock = { 100L },
        )

    fun engineWithBudget(
        gateway: DirectorGateway,
        tools: DirectorTools,
        maxRounds: Int,
        maxTotalRounds: Int,
    ): DirectorEngine = DirectorEngine(
        scope = scope,
        chat = chat,
        contextStore = context,
        settings = settings,
        tools = tools,
        gateway = gateway,
        clock = { 100L },
        maxRounds = maxRounds,
        maxTotalRounds = maxTotalRounds,
    )

    fun close() {
        scope.cancel()
    }
}

class ScriptedKimiGateway(
    private val script: List<ModelCompletion>,
) : DirectorGateway {
    val requests: MutableList<Triple<String, JsonArray, List<ToolSpec>>> = mutableListOf()
    private var call = 0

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
        requests += Triple(apiKey, messages, tools)
        efforts += reasoningEffort
        val completion = script.getOrNull(call) ?: error("No scripted Kimi completion")
        call++
        if (completion.reasoning != null) onDelta(ModelDelta(reasoning = completion.reasoning))
        if (completion.content != null) onDelta(ModelDelta(content = completion.content))
        if (completion.toolCalls.isNotEmpty()) onDelta(ModelDelta(toolCallsChanged = true))
        return completion
    }

    val efforts: MutableList<String> = mutableListOf()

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

internal class EngineFakeContextDao : ContextDao {
    private var checkpoint: ContextCheckpointEntity? = null
    private val events = mutableListOf<ContextEventEntity>()
    private var nextSeq = 1L
    override suspend fun getCheckpoint(): ContextCheckpointEntity? = checkpoint
    override suspend fun putCheckpoint(checkpoint: ContextCheckpointEntity) {
        this.checkpoint = checkpoint
    }
    override suspend fun getEvents(): List<ContextEventEntity> = events.sortedBy { it.seq }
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

internal class CancellationEnforcingTimelineDao(private val delegate: TimelineDao) : TimelineDao {
    override fun observeAll() = delegate.observeAll()
    override suspend fun getById(id: String): TimelineMessageEntity? {
        currentCoroutineContext().ensureActive()
        return delegate.getById(id)
    }
    override suspend fun upsert(message: TimelineMessageEntity) {
        currentCoroutineContext().ensureActive()
        delegate.upsert(message)
    }
    override suspend fun deleteById(id: String) {
        currentCoroutineContext().ensureActive()
        delegate.deleteById(id)
    }
    override suspend fun deleteAll() {
        currentCoroutineContext().ensureActive()
        delegate.deleteAll()
    }
}

internal class CancellationEnforcingPendingPromptDao(
    private val delegate: PendingPromptDao,
    private val onGetActive: () -> Unit = {},
) : PendingPromptDao {
    override suspend fun getAll(): List<PendingPromptEntity> {
        currentCoroutineContext().ensureActive()
        return delegate.getAll()
    }
    override suspend fun getById(id: String): PendingPromptEntity? {
        currentCoroutineContext().ensureActive()
        return delegate.getById(id)
    }
    override suspend fun getActive(): List<PendingPromptEntity> {
        currentCoroutineContext().ensureActive()
        return delegate.getActive().also { onGetActive() }
    }
    override suspend fun upsert(prompt: PendingPromptEntity) {
        currentCoroutineContext().ensureActive()
        delegate.upsert(prompt)
    }
    override suspend fun updateStatus(id: String, status: String) {
        currentCoroutineContext().ensureActive()
        delegate.updateStatus(id, status)
    }
    override suspend fun markRunningPending() {
        currentCoroutineContext().ensureActive()
        delegate.markRunningPending()
    }
}

internal class CancellationEnforcingTriggerDao(
    private val delegate: DirectorTriggerDao,
    private val onListUnconsumed: () -> Unit = {},
) : DirectorTriggerDao {
    override suspend fun insertIgnore(trigger: DirectorTriggerEntity): Long {
        currentCoroutineContext().ensureActive()
        return delegate.insertIgnore(trigger)
    }
    override suspend fun get(key: String): DirectorTriggerEntity? {
        currentCoroutineContext().ensureActive()
        return delegate.get(key)
    }
    override suspend fun listUnconsumed(): List<DirectorTriggerEntity> {
        currentCoroutineContext().ensureActive()
        return delegate.listUnconsumed().also { onListUnconsumed() }
    }
    override suspend fun markConsumed(key: String, at: Long) {
        currentCoroutineContext().ensureActive()
        delegate.markConsumed(key, at)
    }
    override fun observeUnconsumedCount() = delegate.observeUnconsumedCount()
}

internal class CancellationEnforcingContextDao(private val delegate: ContextDao) : ContextDao {
    override suspend fun getCheckpoint(): ContextCheckpointEntity? {
        currentCoroutineContext().ensureActive()
        return delegate.getCheckpoint()
    }
    override suspend fun putCheckpoint(checkpoint: ContextCheckpointEntity) {
        currentCoroutineContext().ensureActive()
        delegate.putCheckpoint(checkpoint)
    }
    override suspend fun getEvents(): List<ContextEventEntity> {
        currentCoroutineContext().ensureActive()
        return delegate.getEvents()
    }
    override suspend fun insertEvent(event: ContextEventEntity): Long {
        currentCoroutineContext().ensureActive()
        return delegate.insertEvent(event)
    }
    override suspend fun deleteEventsUpTo(seq: Long) {
        currentCoroutineContext().ensureActive()
        delegate.deleteEventsUpTo(seq)
    }
    override suspend fun deleteAllEvents() {
        currentCoroutineContext().ensureActive()
        delegate.deleteAllEvents()
    }
}

internal class SuspendingStreamKimiGateway(
    private val partial: String,
    private val started: CompletableDeferred<Unit>,
) : DirectorGateway {
    val requestCount = AtomicInteger(0)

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
        requestCount.incrementAndGet()
        onDelta(ModelDelta(content = partial))
        started.complete(Unit)
        awaitCancellation()
    }

    override suspend fun webSearch(providerId: String, apiKey: String, query: String, count: Int, needContent: Boolean): String =
        """{"search_results":[]}"""

    override suspend fun fetch(providerId: String, apiKey: String, url: String): String = """{"content":""}"""

    override suspend fun testApiKey(providerId: String, apiKey: String, sessionId: String) = Unit
}

internal class RecoveryProbeKimiGateway : DirectorGateway {
    val requestCount = AtomicInteger(0)
    val started = CompletableDeferred<Unit>()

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
        requestCount.incrementAndGet()
        started.complete(Unit)
        return ModelCompletion(
            content = "unexpected recovery run",
            reasoning = null,
            toolCalls = emptyList(),
            usage = null,
            finishReason = "stop",
        )
    }

    override suspend fun webSearch(providerId: String, apiKey: String, query: String, count: Int, needContent: Boolean): String =
        """{"search_results":[]}"""

    override suspend fun fetch(providerId: String, apiKey: String, url: String): String = """{"content":""}"""

    override suspend fun testApiKey(providerId: String, apiKey: String, sessionId: String) = Unit
}
