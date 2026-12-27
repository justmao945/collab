package app.collab.director

import app.collab.data.ChatStore
import app.collab.data.ContextStore
import app.collab.data.SettingsStore
import app.collab.director.ContextCompactor
import app.collab.model.AgentSettings
import app.collab.model.ModelCompletion
import app.collab.model.ModelDelta
import app.collab.model.ModelMessage
import app.collab.model.ModelToolCall
import app.collab.model.ProviderSchemaException
import app.collab.model.ToolSpec
import app.collab.model.WorkerSummary
import app.collab.net.DirectorGateway
import app.collab.net.NodeJson
import app.collab.provider.ModelCatalog
import app.collab.provider.ProviderCatalog
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.supervisorScope
import kotlinx.coroutines.withContext
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

enum class DirectorPhase { THINKING, RESPONDING, TOOL_CALLING }

data class DirectorState(
    val running: Boolean = false,
    val streamingText: String = "",
    val pendingTriggers: Int = 0,
    val phase: DirectorPhase = DirectorPhase.THINKING,
    /** Canonical id of the assistant round that owns the pending/streaming timeline row. */
    val activeAssistantId: String? = null,
) {
    /** True for the whole Director activity: pending, running or handing off between triggers. */
    val active: Boolean get() = running || pendingTriggers > 0
}

/**
 * Thread-safe coalescing buffer between OkHttp SSE callbacks and UI state updates. Only visible
 * answer text is buffered; reasoning/tool deltas are ignored here and never published to the UI.
 */
class StreamBuffer {
    private val lock = Any()
    private val content = StringBuilder()

    fun append(delta: ModelDelta) {
        synchronized(lock) {
            if (delta.content.isNotEmpty()) content.append(delta.content)
        }
    }

    fun drain(): String = synchronized(lock) {
        val c = content.toString()
        content.setLength(0)
        c
    }
}

/**
 * The single serialized Director. Triggers (user prompts, worker completion events) are queued
 * one at a time. The selected provider runs rounds with strict native tools, repairs incomplete
 * tool calls on cancellation/crash, persists encrypted context checkpoints/event tails, and never
 * writes to the database per streamed token.
 */
class DirectorEngine(
    private val scope: CoroutineScope,
    private val chat: ChatStore,
    private val contextStore: ContextStore,
    private val settings: SettingsStore,
    private val tools: DirectorTools,
    private val gateway: DirectorGateway,
    private val clock: () -> Long = System::currentTimeMillis,
    /** Rounds per checkpoint continuation segment. Reaching it no longer stops the task. */
    private val maxRounds: Int = DEFAULT_MAX_ROUNDS,
    /** Overall runaway guard: the total model/tool rounds one trigger may spend. */
    private val maxTotalRounds: Int = DEFAULT_MAX_TOTAL_ROUNDS,
) {
    private sealed interface Trigger {
        val generation: Long
        data class Prompt(val promptId: String, override val generation: Long) : Trigger
        data class WorkerDone(
            val key: String,
            val workerId: String,
            override val generation: Long,
        ) : Trigger
    }

    private data class WorkingContext(
        var messages: MutableList<ModelMessage>,
        var digest: String?,
        var lastPromptTokens: Long,
    )

    private val _state = MutableStateFlow(DirectorState())
    val state: StateFlow<DirectorState> = _state.asStateFlow()

    private val channel = Channel<Trigger>(Channel.UNLIMITED)
    private val counterLock = Any()
    private var pendingCount = 0
    @Volatile
    private var triggerGeneration = 0L
    @Volatile
    private var currentJob: Job? = null
    private var consumerJob: Job? = null

    @Volatile
    private var activePrefix: String = ""
    @Volatile
    private var activeRound: Int = 0

    init {
        consumerJob = scope.launch {
            for (trigger in channel) {
                // Register before starting so interruptCurrent cannot miss a job in the launch gap.
                val job = launch(start = CoroutineStart.LAZY) { runTrigger(trigger) }
                currentJob = job
                job.start()
                job.join()
                if (job.isCancelled && trigger.generation != triggerGeneration) {
                    discardSuperseded(trigger)
                }
                currentJob = null
                // The trigger is released only after its rounds, tools and streaming flush
                // finished, so a queued successor keeps the Director active without an idle gap
                // between triggers.
                synchronized(counterLock) {
                    pendingCount = (pendingCount - 1).coerceAtLeast(0)
                    publishPendingCount()
                }
                _state.update {
                    it.copy(
                        running = false,
                        streamingText = "",
                        phase = DirectorPhase.THINKING,
                        activeAssistantId = null,
                    )
                }
            }
        }
    }

    fun startRecovery() {
        scope.launch {
            runCatching {
                contextStore.loadRepairedAndPersist()
                chat.resetRunningPromptsToPending()
                val prompts = chat.listActivePrompts()
                for (prompt in prompts) {
                    if (prompt.status != ChatStore.PROMPT_CANCELLED) {
                        enqueue(Trigger.Prompt(prompt.id, triggerGeneration))
                    }
                }
                for (trigger in chat.listUnconsumedTriggers()) {
                    enqueue(Trigger.WorkerDone(trigger.key, trigger.workerId, triggerGeneration))
                }
            }
        }
    }

    fun enqueuePrompt(promptId: String) {
        enqueue(Trigger.Prompt(promptId, triggerGeneration))
    }

    suspend fun onWorkerCompletion(worker: WorkerSummary) {
        // One wake per worker execution/completion identity (turn + terminal status), never keyed on
        // mutable timestamps. The durable trigger stores summary-only JSON, never output content.
        val key = "worker_done:${worker.id}:${worker.turn}:${worker.status}"
        val payload = runCatching {
            NodeJson.encodeToString(WorkerSummary.serializer(), worker)
        }.getOrDefault("{}")
        val displayName = worker.name.takeIf { it.isNotBlank() } ?: worker.id
        // Accepting the completion persists the visible notice together with the one-shot
        // trigger; the Director's summary stays a separate later assistant message.
        if (chat.recordWorkerCompletion(key, worker.id, displayName, payload)) {
            enqueue(Trigger.WorkerDone(key, worker.id, triggerGeneration))
        }
    }

    fun stopCurrent() {
        currentJob?.cancel()
    }

    /** Invalidates queued triggers, then waits for active cancellation/context repair to finish. */
    suspend fun interruptCurrent() {
        synchronized(counterLock) { triggerGeneration++ }
        currentJob?.cancelAndJoin()
    }

    suspend fun resetContext() {
        val job = currentJob
        if (job != null) {
            job.cancel()
            job.cancelAndJoin()
        }
        contextStore.clear()
        _state.update { it.copy(streamingText = "") }
    }

    fun stopConsumer() {
        consumerJob?.cancel()
        currentJob?.cancel()
    }

    private fun enqueue(trigger: Trigger) {
        synchronized(counterLock) {
            pendingCount++
            if (channel.trySend(trigger).isFailure) {
                pendingCount = (pendingCount - 1).coerceAtLeast(0)
            }
            publishPendingCount()
        }
    }

    /** Must be called while holding [counterLock] so published counts stay monotonic per change. */
    private fun publishPendingCount() {
        val count = pendingCount
        _state.update { it.copy(pendingTriggers = count) }
    }

    private suspend fun runTrigger(trigger: Trigger) {
        if (trigger.generation != triggerGeneration) {
            discardSuperseded(trigger)
            return
        }
        _state.update {
            it.copy(
                running = true,
                streamingText = "",
                phase = DirectorPhase.THINKING,
                activeAssistantId = null,
            )
        }
        try {
            when (trigger) {
                is Trigger.Prompt -> processPrompt(trigger.promptId)
                is Trigger.WorkerDone -> processWorkerDone(trigger.key, trigger.workerId)
            }
        } catch (e: CancellationException) {
            handleCancellation(trigger)
            throw e
        } catch (e: Exception) {
            handleFailure(trigger, e)
        } finally {
            activePrefix = ""
            activeRound = 0
            _state.update {
                it.copy(
                    running = false,
                    streamingText = "",
                    phase = DirectorPhase.THINKING,
                    activeAssistantId = null,
                )
            }
        }
    }

    private suspend fun processPrompt(promptId: String) {
        val prompt = chat.getPrompt(promptId) ?: return
        if (prompt.status == ChatStore.PROMPT_DONE || prompt.status == ChatStore.PROMPT_CANCELLED) return
        val agentSettings = settings.getAgentSettings()
        val provider = ProviderCatalog.require(
            ModelCatalog.resolve(agentSettings.providerId, agentSettings.modelId).providerId,
        )
        val apiKey = settings.readApiKey(provider.id)
        if (apiKey.isNullOrBlank()) {
            chat.upsertAssistantMessage(
                id = "error:$promptId",
                content = "",
                status = ChatStore.STATUS_ERROR_NO_KEY,
                createdAt = clock(),
            )
            chat.markPromptDone(promptId)
            return
        }
        chat.markPromptRunning(promptId)
        val work = loadWorkingContext()
        val prefix = "assistant:$promptId"
        val existingFinal = findFinalAssistant(work.messages, prefix)
        if (existingFinal != null) {
            persistExistingFinal(existingFinal)
            chat.markPromptDone(promptId)
            return
        }
        val userMessage = ModelMessage(
            localId = "prompt:$promptId",
            role = "user",
            content = prompt.text,
            createdAt = prompt.createdAt,
        )
        appendIfAbsent(work, userMessage)
        val startRound = nextRound(work.messages, prefix)
        maybeCompact(work, agentSettings)
        val finished = runAgentLoop(
            work = work,
            agentSettings = agentSettings,
            apiKey = apiKey,
            prefix = prefix,
            startRound = startRound,
        )
        if (finished) {
            chat.markPromptDone(promptId)
        } else {
            chat.upsertAssistantMessage(
                id = "error:$promptId",
                content = "Stopped after ${totalRoundBudget()} tool rounds.",
                status = ChatStore.STATUS_ERROR,
                createdAt = clock(),
            )
            chat.markPromptDone(promptId)
        }
    }

    private suspend fun processWorkerDone(key: String, workerId: String) {
        val agentSettings = settings.getAgentSettings()
        val provider = ProviderCatalog.require(
            ModelCatalog.resolve(agentSettings.providerId, agentSettings.modelId).providerId,
        )
        val apiKey = settings.readApiKey(provider.id)
        if (apiKey.isNullOrBlank()) {
            chat.markTriggerConsumed(key)
            return
        }
        val work = loadWorkingContext()
        val prefix = "assistant:worker:$key"
        val existingFinal = findFinalAssistant(work.messages, prefix)
        if (existingFinal != null) {
            persistExistingFinal(existingFinal)
            chat.markTriggerConsumed(key)
            return
        }
        val userMessage = ModelMessage(
            localId = "worker_done:$key",
            role = "user",
            content = "Worker completion event for $workerId. Its public WorkerSummary is available " +
                "only through task_status (status, stats and metrics); summarize visible status and " +
                "stats, continue or delegate follow-up work if needed, and never invent output content.",
            createdAt = clock(),
        )
        appendIfAbsent(work, userMessage)
        maybeCompact(work, agentSettings)
        val startRound = nextRound(work.messages, prefix)
        val finished = runAgentLoop(
            work = work,
            agentSettings = agentSettings,
            apiKey = apiKey,
            prefix = prefix,
            startRound = startRound,
        )
        chat.markTriggerConsumed(key)
        if (!finished) {
            chat.upsertAssistantMessage(
                id = "error:worker:$key",
                content = "Stopped after ${totalRoundBudget()} tool rounds.",
                status = ChatStore.STATUS_ERROR,
                createdAt = clock(),
            )
        }
    }

    /**
     * Runs provider tool rounds until a final assistant message without tool calls was persisted
     * (returns true), or until the overall runaway guard of [totalRoundBudget] rounds is spent
     * (returns false). Rounds run in segments of [maxRounds]; when a segment is exhausted the task
     * automatically continues from the persisted checkpoint at the next unpersisted round index,
     * so the original prompt/worker_done message is neither re-appended nor re-run.
     */
    private suspend fun runAgentLoop(
        work: WorkingContext,
        agentSettings: AgentSettings,
        apiKey: String,
        prefix: String,
        startRound: Int,
    ): Boolean {
        val totalBudget = totalRoundBudget()
        val segmentSize = maxRounds.coerceAtLeast(1)
        var current = work
        var nextStart = startRound
        var roundsSpent = 0
        while (roundsSpent < totalBudget) {
            val segment = runRoundSegment(
                work = current,
                agentSettings = agentSettings,
                apiKey = apiKey,
                prefix = prefix,
                startRound = nextStart,
                roundBudget = minOf(segmentSize, totalBudget - roundsSpent),
            )
            roundsSpent += segment.roundsRun
            if (segment.finished) return true
            if (roundsSpent >= totalBudget) break
            // Automatic continuation past the segment boundary: reload the persisted context and
            // resume at the next unpersisted round instead of stopping the task.
            current = loadWorkingContext()
            nextStart = nextRound(current.messages, prefix)
        }
        saveCheckpoint(current)
        return false
    }

    private data class RoundSegmentOutcome(val finished: Boolean, val roundsRun: Int)

    private suspend fun runRoundSegment(
        work: WorkingContext,
        agentSettings: AgentSettings,
        apiKey: String,
        prefix: String,
        startRound: Int,
        roundBudget: Int,
    ): RoundSegmentOutcome {
        var round = startRound
        while (round < startRound + roundBudget) {
            activePrefix = prefix
            activeRound = round
            _state.update {
                it.copy(
                    streamingText = "",
                    phase = DirectorPhase.THINKING,
                    activeAssistantId = "$prefix:$round",
                )
            }
            val provider = ProviderCatalog.require(
                ModelCatalog.resolve(agentSettings.providerId, agentSettings.modelId).providerId,
            )
            val wireMessages = ModelMessageCodec.toWireMessages(
                systemPrompt = agentSettings.prompt,
                digest = work.digest,
                messages = work.messages,
                provider = provider,
            )
            val completion = streamRound(
                agentSettings = agentSettings,
                apiKey = apiKey,
                messages = wireMessages,
                tools = tools.specs(),
            )
            // A cancelled request must not append a late completion or visible response after the
            // user's replacement prompt has interrupted this round.
            currentCoroutineContext().ensureActive()
            val toolCalls = normalizeToolCalls(completion.toolCalls, round)
            val assistantLocalId = "$prefix:$round"
            val assistantMessage = ModelMessage(
                localId = assistantLocalId,
                role = "assistant",
                content = completion.content?.takeIf { it.isNotEmpty() },
                reasoningContent = completion.reasoning?.takeIf { it.isNotEmpty() },
                toolCalls = toolCalls,
                createdAt = clock(),
            )
            if (
                assistantMessage.content == null &&
                assistantMessage.reasoningContent == null &&
                toolCalls.isEmpty()
            ) {
                throw ProviderSchemaException("The model returned an empty completion.")
            }
            appendCanonical(work, assistantMessage)
            completion.usage?.promptTokens?.let { tokens ->
                work.lastPromptTokens = tokens.toLong().coerceAtLeast(0)
                contextStore.updatePromptTokens(work.lastPromptTokens)
            }
            val visibleContent = assistantMessage.content
            if (!visibleContent.isNullOrBlank()) {
                chat.upsertAssistantMessage(
                    id = assistantLocalId,
                    content = visibleContent,
                    status = ChatStore.STATUS_COMPLETE,
                    createdAt = assistantMessage.createdAt,
                )
            }
            _state.update { it.copy(streamingText = "") }

            if (toolCalls.isEmpty()) {
                saveCheckpoint(work)
                maybeCompact(work, agentSettings)
                return RoundSegmentOutcome(finished = true, roundsRun = round - startRound + 1)
            }

            _state.update { it.copy(phase = DirectorPhase.TOOL_CALLING) }
            // Every tool call in the assistant message starts concurrently (like omp); results
            // are persisted in the original call order once the batch settles.
            val results = executeToolBatch(toolCalls, assistantLocalId)
            currentCoroutineContext().ensureActive()
            for ((call, resultJson) in toolCalls.zip(results)) {
                val toolMessage = ModelMessageCodec.toolResultMessage(
                    localId = "tool:$assistantLocalId:${call.id}",
                    call = call,
                    resultJson = resultJson,
                    createdAt = clock(),
                )
                appendCanonical(work, toolMessage)
            }
            saveCheckpoint(work)
            maybeCompact(work, agentSettings)
            round++
        }
        saveCheckpoint(work)
        return RoundSegmentOutcome(finished = false, roundsRun = round - startRound)
    }

    private fun totalRoundBudget(): Int = maxTotalRounds.coerceAtLeast(maxRounds.coerceAtLeast(1))

    /**
     * Launches all tool calls of one assistant message concurrently. A [supervisorScope] keeps
     * an unexpected failure in one call from cancelling its siblings, while cancellation of the
     * Director round cancels every in-flight tool. Results preserve the original call order.
     */
    private suspend fun executeToolBatch(
        toolCalls: List<ModelToolCall>,
        assistantLocalId: String,
    ): List<String> = supervisorScope {
        toolCalls.map { call ->
            async {
                try {
                    tools.execute(call, assistantLocalId)
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    buildJsonObject {
                        put(
                            "error",
                            buildJsonObject {
                                put("code", "tool_failed")
                                put("message", (e.message ?: "Tool failed.").take(600))
                            },
                        )
                    }.toString()
                }
            }
        }.awaitAll()
    }

    private suspend fun streamRound(
        agentSettings: AgentSettings,
        apiKey: String,
        messages: JsonArray,
        tools: List<ToolSpec>,
    ): ModelCompletion = coroutineScope {
        val buffer = StreamBuffer()
        var text = ""
        val flushJob = launch {
            while (isActive) {
                delay(STREAM_COALESCE_MS)
                val contentDelta = buffer.drain()
                if (contentDelta.isNotEmpty()) {
                    text += contentDelta
                    _state.update {
                        it.copy(streamingText = text, phase = DirectorPhase.RESPONDING)
                    }
                }
            }
        }
        try {
            val sessionId = settings.getOrCreateSessionId()
            gateway.streamChat(
                providerId = agentSettings.providerId,
                modelId = agentSettings.modelId,
                apiKey = apiKey,
                sessionId = sessionId,
                messages = messages,
                tools = tools,
                reasoningEffort = agentSettings.effort,
                onDelta = { delta -> buffer.append(delta) },
            )
        } finally {
            flushJob.cancel()
            val contentDelta = buffer.drain()
            if (contentDelta.isNotEmpty()) {
                text += contentDelta
                _state.update {
                    it.copy(streamingText = text, phase = DirectorPhase.RESPONDING)
                }
            }
        }
    }

    private suspend fun loadWorkingContext(): WorkingContext {
        val loaded = contextStore.loadRepairedAndPersist()
        return WorkingContext(
            messages = loaded.messages.toMutableList(),
            digest = loaded.digest,
            lastPromptTokens = loaded.lastPromptTokens,
        )
    }

    private suspend fun appendIfAbsent(work: WorkingContext, message: ModelMessage) {
        val localId = message.localId
        if (localId != null && work.messages.any { it.localId == localId }) return
        if (contextStore.append(message)) {
            work.messages += message
        }
    }

    private suspend fun appendCanonical(work: WorkingContext, message: ModelMessage) {
        val localId = message.localId
        if (localId != null && work.messages.any { it.localId == localId }) return
        if (contextStore.append(message)) {
            work.messages += message
        }
    }

    private suspend fun saveCheckpoint(work: WorkingContext) {
        contextStore.saveCheckpoint(
            messages = work.messages,
            digest = work.digest,
            lastPromptTokens = work.lastPromptTokens,
        )
    }

    private suspend fun maybeCompact(
        work: WorkingContext,
        agentSettings: AgentSettings,
    ) {
        val threshold = agentSettings.thresholdTokens
        val systemTokens = ContextCompactor.estimateTextTokens(agentSettings.prompt).toLong()
        val budget = (threshold - systemTokens).coerceAtLeast(1).coerceAtMost(Int.MAX_VALUE.toLong()).toInt()
        val estimated = ContextCompactor.estimateTokens(work.messages, work.digest)
        val overProviderThreshold = work.lastPromptTokens >= threshold
        val overEstimate = estimated >= budget
        if (!overProviderThreshold && !overEstimate) return

        var result = ContextCompactor.compact(work.messages, budget, work.digest)
        if (!result.changed && overProviderThreshold && estimated > 4) {
            result = ContextCompactor.compact(
                messages = work.messages,
                thresholdTokens = (estimated * 3 / 4).coerceAtLeast(1),
                previousDigest = work.digest,
            )
        }
        if (!result.changed) return
        work.messages = result.messages.toMutableList()
        work.digest = result.digest
        work.lastPromptTokens = 0
        saveCheckpoint(work)
    }

    private fun findFinalAssistant(messages: List<ModelMessage>, prefix: String): ModelMessage? {
        return messages.lastOrNull { message ->
            message.role == "assistant" &&
                message.toolCalls.isEmpty() &&
                !message.content.isNullOrBlank() &&
                message.localId?.startsWith("$prefix:") == true
        }
    }

    private suspend fun persistExistingFinal(message: ModelMessage) {
        val id = message.localId ?: return
        chat.upsertAssistantMessage(
            id = id,
            content = message.content.orEmpty(),
            status = ChatStore.STATUS_COMPLETE,
            createdAt = message.createdAt.takeIf { it > 0 } ?: clock(),
        )
    }

    private fun nextRound(messages: List<ModelMessage>, prefix: String): Int {
        var maxRound = -1
        val regex = Regex("^${Regex.escape(prefix)}:(\\d+)$")
        for (message in messages) {
            val localId = message.localId ?: continue
            val match = regex.matchEntire(localId) ?: continue
            val value = match.groupValues[1].toIntOrNull() ?: continue
            if (message.role == "assistant" && value > maxRound) maxRound = value
        }
        return maxRound + 1
    }

    private fun normalizeToolCalls(
        calls: List<ModelToolCall>,
        round: Int,
    ): List<ModelToolCall> {
        val seen = mutableSetOf<String>()
        return calls.mapIndexed { index, call ->
            var id = call.id.trim()
            if (id.isEmpty() || seen.contains(id)) {
                var candidate = "call_${round}_$index"
                var suffix = 1
                while (seen.contains(candidate)) candidate = "call_${round}_${index}_${suffix++}"
                id = candidate
            }
            seen += id
            ModelToolCall(id = id, name = call.name.trim(), arguments = call.arguments)
        }
    }

    private suspend fun discardSuperseded(trigger: Trigger) {
        when (trigger) {
            is Trigger.Prompt -> runCatching { chat.markPromptCancelled(trigger.promptId) }
            is Trigger.WorkerDone -> runCatching { chat.markTriggerConsumed(trigger.key) }
        }
    }

    private suspend fun handleCancellation(trigger: Trigger) {
        val partial = _state.value.streamingText
        val prefix = activePrefix
        val round = activeRound
        withContext(NonCancellable) {
            if (partial.isNotBlank() && prefix.isNotBlank()) {
                runCatching {
                    chat.upsertAssistantMessage(
                        id = "stopped:$prefix:$round",
                        content = partial,
                        status = ChatStore.STATUS_STOPPED,
                        createdAt = clock(),
                    )
                }
            }
            runCatching { contextStore.loadRepairedAndPersist() }
            when (trigger) {
                is Trigger.Prompt -> runCatching { chat.markPromptCancelled(trigger.promptId) }
                is Trigger.WorkerDone -> runCatching { chat.markTriggerConsumed(trigger.key) }
            }
        }
    }

    private suspend fun handleFailure(trigger: Trigger, error: Exception) {
        runCatching { contextStore.loadRepairedAndPersist() }
        val message = error.message?.take(600).orEmpty()
        when (trigger) {
            is Trigger.Prompt -> {
                runCatching {
                    chat.upsertAssistantMessage(
                        id = "error:${trigger.promptId}",
                        content = message,
                        status = ChatStore.STATUS_ERROR,
                        createdAt = clock(),
                    )
                    chat.markPromptDone(trigger.promptId)
                }
            }

            is Trigger.WorkerDone -> {
                runCatching {
                    if (message.isNotBlank()) {
                        chat.upsertAssistantMessage(
                            id = "error:worker:${trigger.key}",
                            content = message,
                            status = ChatStore.STATUS_ERROR,
                            createdAt = clock(),
                        )
                    }
                    chat.markTriggerConsumed(trigger.key)
                }
            }
        }
    }

    companion object {
        /**
         * Rounds between automatic checkpoint continuations. A task that keeps making tool calls
         * is no longer stopped here; it continues from its persisted context.
         */
        const val DEFAULT_MAX_ROUNDS = 16

        /** Overall runaway guard for a single Director trigger. */
        const val DEFAULT_MAX_TOTAL_ROUNDS = 64
        const val STREAM_COALESCE_MS = 40L
    }
}
