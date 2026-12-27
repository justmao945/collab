package app.collab.director

import app.collab.data.ChatStore
import app.collab.data.ContextStore
import app.collab.data.SettingsStore
import app.collab.model.AgentSettings
import app.collab.model.ModelCompletion
import app.collab.model.ModelMessage
import app.collab.model.ModelToolCall
import app.collab.model.ProviderSchemaException
import app.collab.model.WorkerSummary
import app.collab.net.DirectorGateway
import app.collab.net.NodeJson
import app.collab.provider.ModelCatalog
import app.collab.provider.ProviderCatalog
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.JsonArray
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
    private val _state = MutableStateFlow(DirectorState())
    val state: StateFlow<DirectorState> = _state.asStateFlow()
    private val context = DirectorContextBuffer(chat, contextStore, clock)

    private val channel = Channel<DirectorTrigger>(Channel.UNLIMITED)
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
                    discardDirectorTrigger(trigger, chat)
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
            recoverDirectorContext(
                chat = chat,
                contextStore = contextStore,
                state = _state,
                clock = clock,
                generation = triggerGeneration,
                enqueue = ::enqueue,
            )
        }
    }

    fun enqueuePrompt(promptId: String) {
        enqueue(DirectorTrigger.Prompt(promptId, triggerGeneration))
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
            enqueue(DirectorTrigger.WorkerDone(key, worker.id, triggerGeneration))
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
        _state.update { it.copy(streamingText = "", lastPromptTokens = null) }
    }

    fun stopConsumer() {
        consumerJob?.cancel()
        currentJob?.cancel()
    }

    private fun enqueue(trigger: DirectorTrigger) {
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

    private suspend fun runTrigger(trigger: DirectorTrigger) {
        if (trigger.generation != triggerGeneration) {
            discardDirectorTrigger(trigger, chat)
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
                is DirectorTrigger.Prompt -> processPrompt(trigger.promptId)
                is DirectorTrigger.WorkerDone -> processWorkerDone(trigger.key, trigger.workerId)
            }
        } catch (e: CancellationException) {
            handleDirectorCancellation(
                trigger = trigger,
                chat = chat,
                contextStore = contextStore,
                state = _state,
                activePrefix = activePrefix,
                activeRound = activeRound,
                clock = clock,
            )
            throw e
        } catch (e: Exception) {
            handleDirectorFailure(trigger, chat, contextStore, clock, e)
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
        val work = context.load()
        val prefix = "assistant:$promptId"
        val existingFinal = context.findFinalAssistant(work.messages, prefix)
        if (existingFinal != null) {
            context.persistExistingFinal(existingFinal)
            chat.markPromptDone(promptId)
            return
        }
        val userMessage = ModelMessage(
            localId = "prompt:$promptId",
            role = "user",
            content = prompt.text,
            createdAt = prompt.createdAt,
        )
        context.appendIfAbsent(work, userMessage)
        val startRound = context.nextRound(work.messages, prefix)
        context.maybeCompact(work, agentSettings, DirectorPrompt.systemPrompt(tools.specs())) {
            _state.update { it.copy(lastPromptTokens = null) }
        }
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
        val work = context.load()
        val prefix = "assistant:worker:$key"
        val existingFinal = context.findFinalAssistant(work.messages, prefix)
        if (existingFinal != null) {
            context.persistExistingFinal(existingFinal)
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
        context.appendIfAbsent(work, userMessage)
        context.maybeCompact(work, agentSettings, DirectorPrompt.systemPrompt(tools.specs())) {
            _state.update { it.copy(lastPromptTokens = null) }
        }
        val startRound = context.nextRound(work.messages, prefix)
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
            current = context.load()
            nextStart = context.nextRound(current.messages, prefix)
        }
        context.saveCheckpoint(current)
        return false
    }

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
            val toolSpecs = tools.specs()
            val wireMessages = ModelMessageCodec.toWireMessages(
                systemPrompt = DirectorPrompt.systemPrompt(toolSpecs),
                digest = work.digest,
                messages = work.messages,
                provider = provider,
            )
            val completion = streamDirectorRound(
                gateway = gateway,
                settings = settings,
                state = _state,
                agentSettings = agentSettings,
                apiKey = apiKey,
                messages = wireMessages,
                tools = toolSpecs,
            )
            // A cancelled request must not append a late completion or visible response after the
            // user's replacement prompt has interrupted this round.
            currentCoroutineContext().ensureActive()
            val toolCalls = context.normalizeToolCalls(completion.toolCalls, round)
            val assistantLocalId = "$prefix:$round"
            val assistantMessage = ModelMessage(
                localId = assistantLocalId,
                role = "assistant",
                content = completion.content?.takeIf { it.isNotBlank() },
                reasoningContent = completion.reasoning?.takeIf { it.isNotBlank() },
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
            context.appendCanonical(work, assistantMessage)
            completion.usage?.promptTokens?.let { tokens ->
                work.lastPromptTokens = tokens.toLong().coerceAtLeast(0)
                contextStore.updatePromptTokens(work.lastPromptTokens)
                _state.update { it.copy(lastPromptTokens = work.lastPromptTokens) }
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
                context.saveCheckpoint(work)
                context.maybeCompact(work, agentSettings, DirectorPrompt.systemPrompt(toolSpecs)) {
                    _state.update { it.copy(lastPromptTokens = null) }
                }
                return RoundSegmentOutcome(finished = true, roundsRun = round - startRound + 1)
            }

            _state.update { it.copy(phase = DirectorPhase.TOOL_CALLING) }
            // Every tool call in the assistant message starts concurrently (like omp); results
            // are persisted in the original call order once the batch settles.
            val results = executeDirectorToolBatch(tools, toolCalls, assistantLocalId)
            currentCoroutineContext().ensureActive()
            for ((call, resultJson) in toolCalls.zip(results)) {
                val toolMessage = ModelMessageCodec.toolResultMessage(
                    localId = "tool:$assistantLocalId:${call.id}",
                    call = call,
                    resultJson = resultJson,
                    createdAt = clock(),
                )
                context.appendCanonical(work, toolMessage)
            }
            context.saveCheckpoint(work)
            context.maybeCompact(work, agentSettings, DirectorPrompt.systemPrompt(toolSpecs)) {
                _state.update { it.copy(lastPromptTokens = null) }
            }
            round++
        }
        context.saveCheckpoint(work)
        return RoundSegmentOutcome(finished = false, roundsRun = round - startRound)
    }

    private fun totalRoundBudget(): Int = maxTotalRounds.coerceAtLeast(maxRounds.coerceAtLeast(1))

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
