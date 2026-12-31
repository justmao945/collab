package app.collab.director

import app.collab.data.ChatStore
import app.collab.data.ContextStore
import app.collab.data.ScheduleStore
import app.collab.data.SettingsStore
import app.collab.model.AgentSettings
import app.collab.model.ModelMessage
import app.collab.model.ProviderSchemaException
import app.collab.net.DirectorGateway
import app.collab.provider.ModelCatalog
import app.collab.provider.ProviderCatalog
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.update

/**
 * Executes one Director trigger: prompt or worker_done. Owns the persisted context buffer and the
 * per-round system prompt (including bounded memory injection), token budget and schedule status.
 */
internal class DirectorTriggerProcessor(
    private val chat: ChatStore,
    private val contextStore: ContextStore,
    private val settings: SettingsStore,
    private val tools: DirectorTools,
    private val gateway: DirectorGateway,
    private val clock: () -> Long,
    private val maxRounds: Int,
    private val maxTotalRounds: Int,
    private val schedules: ScheduleStore,
    private val state: MutableStateFlow<DirectorState>,
) {
    private val context = DirectorContextBuffer(chat, contextStore, clock)

    @Volatile
    var activePrefix: String = ""
        private set

    @Volatile
    var activeRound: Int = 0
        private set

    suspend fun processPrompt(promptId: String): TriggerOutcome {
        val prompt = chat.getPrompt(promptId) ?: return TriggerOutcome.ERROR
        if (prompt.status == ChatStore.PROMPT_DONE || prompt.status == ChatStore.PROMPT_CANCELLED) {
            return TriggerOutcome.SUCCESS
        }
        val scheduleId = chat.scheduleIdForPrompt(promptId)
        if (scheduleId != null) {
            val schedule = schedules.get(scheduleId)
            val projectId = schedule?.projectId
            if (schedule == null || !tools.projectAvailable(projectId)) {
                val target = projectId?.take(128) ?: "unpaired"
                chat.upsertAssistantMessage(
                    id = "error:$promptId",
                    content = "Scheduled run skipped: target project '$target' is unavailable on paired Agent Nodes.",
                    status = ChatStore.STATUS_ERROR,
                    createdAt = clock(),
                )
                chat.markPromptDone(promptId)
                return TriggerOutcome.ERROR
            }
        }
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
            return TriggerOutcome.ERROR
        }
        chat.markPromptRunning(promptId)
        val work = context.load()
        val prefix = "assistant:$promptId"
        val existingFinal = context.findFinalAssistant(work.messages, prefix)
        if (existingFinal != null) {
            context.persistExistingFinal(existingFinal)
            chat.markPromptDone(promptId)
            return TriggerOutcome.SUCCESS
        }
        val userMessage = ModelMessage(
            localId = "prompt:$promptId",
            role = "user",
            content = prompt.text,
            createdAt = prompt.createdAt,
        )
        context.appendIfAbsent(work, userMessage)
        val startRound = context.nextRound(work.messages, prefix)
        context.maybeCompact(work, agentSettings, currentSystemPrompt()) {
            state.update { it.copy(lastPromptTokens = null) }
        }
        val finished = try {
            runAgentLoop(
                work = work,
                agentSettings = agentSettings,
                apiKey = apiKey,
                prefix = prefix,
                startRound = startRound,
                tokenBudget = settings.getTokenBudget(),
            )
        } catch (e: TokenBudgetExceededException) {
            chat.markPromptDone(promptId)
            throw e
        }
        if (finished) {
            chat.markPromptDone(promptId)
            return TriggerOutcome.SUCCESS
        }
        chat.upsertAssistantMessage(
            id = "error:$promptId",
            content = "Stopped after ${totalRoundBudget()} tool rounds.",
            status = ChatStore.STATUS_ERROR,
            createdAt = clock(),
        )
        chat.markPromptDone(promptId)
        return TriggerOutcome.ERROR
    }

    suspend fun processWorkerDone(key: String, workerId: String): TriggerOutcome {
        val agentSettings = settings.getAgentSettings()
        val provider = ProviderCatalog.require(
            ModelCatalog.resolve(agentSettings.providerId, agentSettings.modelId).providerId,
        )
        val apiKey = settings.readApiKey(provider.id)
        if (apiKey.isNullOrBlank()) {
            chat.markTriggerConsumed(key)
            return TriggerOutcome.ERROR
        }
        val work = context.load()
        val prefix = "assistant:worker:$key"
        val existingFinal = context.findFinalAssistant(work.messages, prefix)
        if (existingFinal != null) {
            context.persistExistingFinal(existingFinal)
            chat.markTriggerConsumed(key)
            return TriggerOutcome.SUCCESS
        }
        val baseMessage = tools.workerDoneBaseMessage(workerId)
        val digest = tools.workerDoneDigest(workerId)
        val userMessage = ModelMessage(
            localId = "worker_done:$key",
            role = "user",
            content = baseMessage,
            createdAt = clock(),
        )
        context.appendIfAbsent(work, userMessage)
        // Result digest is injected only into wire messages for this trigger (memory-only; never
        // persisted to Room). Older Nodes without the result route use the stats-only message.
        val memoryOnly = if (digest != null) {
            mapOf("worker_done:$key" to "$baseMessage\n\n$digest")
        } else {
            emptyMap()
        }
        context.maybeCompact(work, agentSettings, currentSystemPrompt()) {
            state.update { it.copy(lastPromptTokens = null) }
        }
        val startRound = context.nextRound(work.messages, prefix)
        val finished = try {
            runAgentLoop(
                work = work,
                agentSettings = agentSettings,
                apiKey = apiKey,
                prefix = prefix,
                startRound = startRound,
                tokenBudget = settings.getTokenBudget(),
                memoryOnlyContent = memoryOnly,
            )
        } catch (e: TokenBudgetExceededException) {
            chat.markTriggerConsumed(key)
            throw e
        }
        chat.markTriggerConsumed(key)
        if (!finished) {
            chat.upsertAssistantMessage(
                id = "error:worker:$key",
                content = "Stopped after ${totalRoundBudget()} tool rounds.",
                status = ChatStore.STATUS_ERROR,
                createdAt = clock(),
            )
            return TriggerOutcome.ERROR
        }
        return TriggerOutcome.SUCCESS
    }

    private suspend fun currentSystemPrompt(): String =
        DirectorPrompt.systemPrompt(tools.specs(), tools.memorySection())

    private suspend fun runAgentLoop(
        work: WorkingContext,
        agentSettings: AgentSettings,
        apiKey: String,
        prefix: String,
        startRound: Int,
        tokenBudget: Int,
        memoryOnlyContent: Map<String, String> = emptyMap(),
    ): Boolean {
        val totalBudget = totalRoundBudget()
        val segmentSize = maxRounds.coerceAtLeast(1)
        var current = work
        var nextStart = startRound
        var roundsSpent = 0
        val meter = TokenMeter()
        while (roundsSpent < totalBudget) {
            val segment = runRoundSegment(
                work = current,
                agentSettings = agentSettings,
                apiKey = apiKey,
                prefix = prefix,
                startRound = nextStart,
                roundBudget = minOf(segmentSize, totalBudget - roundsSpent),
                meter = meter,
                tokenBudget = tokenBudget,
                memoryOnlyContent = memoryOnlyContent,
            )
            roundsSpent += segment.roundsRun
            if (segment.finished) return true
            if (roundsSpent >= totalBudget) break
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
        meter: TokenMeter,
        tokenBudget: Int,
        memoryOnlyContent: Map<String, String> = emptyMap(),
    ): RoundSegmentOutcome {
        var round = startRound
        val toolSpecs = tools.specs()
        while (round < startRound + roundBudget) {
            activePrefix = prefix
            activeRound = round
            state.update {
                it.copy(
                    streamingText = "",
                    phase = DirectorPhase.THINKING,
                    activeAssistantId = "$prefix:$round",
                )
            }
            val provider = ProviderCatalog.require(
                ModelCatalog.resolve(agentSettings.providerId, agentSettings.modelId).providerId,
            )
            val systemPrompt = DirectorPrompt.systemPrompt(toolSpecs, tools.memorySection())
            val wireMessages = ModelMessageCodec.toWireMessages(
                systemPrompt = systemPrompt,
                digest = work.digest,
                messages = work.messages,
                provider = provider,
                memoryOnlyContent = memoryOnlyContent,
            )
            val completion = streamDirectorRound(
                gateway = gateway,
                settings = settings,
                state = state,
                agentSettings = agentSettings,
                apiKey = apiKey,
                messages = wireMessages,
                tools = toolSpecs,
            )
            currentCoroutineContext().ensureActive()
            val used = completion.usage?.let { usage ->
                val sum = (usage.promptTokens ?: 0).toLong() + (usage.completionTokens ?: 0).toLong()
                if (sum > 0) sum else usage.totalTokens?.toLong() ?: 0L
            } ?: 0L
            meter.used += used
            if (tokenBudget > 0 && meter.used > tokenBudget) {
                throw TokenBudgetExceededException(meter.used, tokenBudget)
            }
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
                state.update { it.copy(lastPromptTokens = work.lastPromptTokens) }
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
            state.update { it.copy(streamingText = "") }

            if (toolCalls.isEmpty()) {
                context.saveCheckpoint(work)
                context.maybeCompact(work, agentSettings, systemPrompt) {
                    state.update { it.copy(lastPromptTokens = null) }
                }
                return RoundSegmentOutcome(finished = true, roundsRun = round - startRound + 1)
            }

            state.update { it.copy(phase = DirectorPhase.TOOL_CALLING) }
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
            context.maybeCompact(work, agentSettings, systemPrompt) {
                state.update { it.copy(lastPromptTokens = null) }
            }
            round++
        }
        context.saveCheckpoint(work)
        return RoundSegmentOutcome(finished = false, roundsRun = round - startRound)
    }

    private fun totalRoundBudget(): Int = maxTotalRounds.coerceAtLeast(maxRounds.coerceAtLeast(1))
}
