package app.collab.director

import app.collab.data.ChatStore
import app.collab.data.ContextStore
import app.collab.data.SettingsStore
import app.collab.model.AgentSettings
import app.collab.model.ModelMessage
import app.collab.model.ProviderSchemaException
import app.collab.net.DirectorGateway
import app.collab.provider.ModelCatalog
import app.collab.provider.ProviderCatalog
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.update

/**
 * Executes one Director trigger: prompt or worker_done. Owns the persisted context buffer and the
 * per-round system prompt (including bounded memory injection).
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
    private val state: MutableStateFlow<DirectorState>,
    private val memoryMaintenance: MemoryMaintenance? = null,
    private val backgroundScope: CoroutineScope? = null,
) {
    private val context = DirectorContextBuffer(chat, contextStore, clock)
    private val summarizer: ContextSummarizer = LlmContextSummarizer(gateway, settings)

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
        maybeCompact(work, agentSettings, currentSystemPrompt(latestUserQuery(work)))
        val finished = runAgentLoop(
            work = work,
            agentSettings = agentSettings,
            apiKey = apiKey,
            prefix = prefix,
            startRound = startRound,
        )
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
        val done = tools.workerDoneContent(workerId)
        val baseMessage = done.baseMessage
        val userMessage = ModelMessage(
            localId = "worker_done:$key",
            role = "user",
            content = baseMessage,
            createdAt = clock(),
        )
        context.appendIfAbsent(work, userMessage)
        // Result digest and memory-candidate counts are injected only into wire messages for this
        // trigger (memory-only; never persisted to Room). Older Nodes use the stats-only message.
        val memoryOnly = if (done.content != baseMessage) {
            mapOf("worker_done:$key" to done.content)
        } else {
            emptyMap()
        }
        maybeCompact(work, agentSettings, currentSystemPrompt(latestUserQuery(work)))
        val startRound = context.nextRound(work.messages, prefix)
        val finished = runAgentLoop(
            work = work,
            agentSettings = agentSettings,
            apiKey = apiKey,
            prefix = prefix,
            startRound = startRound,
            memoryOnlyContent = memoryOnly,
            allowMemoryWrite = false,
        )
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

    private suspend fun maybeCompact(
        work: WorkingContext,
        agentSettings: AgentSettings,
        systemPrompt: String,
    ) {
        val changed = context.maybeCompact(
            work = work,
            agentSettings = agentSettings,
            systemPrompt = systemPrompt,
            summarizer = summarizer,
        ) { compacted ->
            triggerCompactionExtraction(compacted)
        }
        if (changed) {
            val estimated = work.lastPromptTokens
            state.update {
                it.copy(
                    lastPromptTokens = estimated,
                    lastCachedPromptTokens = null,
                )
            }
        }
    }

    private fun triggerCompactionExtraction(compacted: List<ModelMessage>) {
        val maintenance = memoryMaintenance ?: return
        val scope = backgroundScope ?: return
        val transcript = extractionTranscript(compacted)
        if (transcript.isBlank()) return
        maintenance.extractInBackground(scope, transcript, tools.currentProjectId)
    }

    private fun extractionTranscript(messages: List<ModelMessage>): String =
        messages.mapNotNull { message ->
            val content = message.content?.trim().orEmpty()
            if (content.isEmpty()) return@mapNotNull null
            val label = when (message.role) {
                "user" -> "user"
                "assistant" -> "assistant"
                "tool" -> "tool(${message.name?.takeIf { it.isNotBlank() } ?: "tool"})"
                else -> return@mapNotNull null
            }
            "$label: ${content.take(2000)}"
        }.joinToString("\n\n")

    private suspend fun currentSystemPrompt(query: String?): String =
        DirectorPrompt.systemPrompt(
            tools.specs(),
            tools.memorySection(query),
            maxParallelTasks = settings.getMaxParallelTasks(),
        )

    private fun latestUserQuery(work: WorkingContext): String? =
        work.messages.lastOrNull { it.role == "user" }?.content

    private suspend fun runAgentLoop(
        work: WorkingContext,
        agentSettings: AgentSettings,
        apiKey: String,
        prefix: String,
        startRound: Int,
        memoryOnlyContent: Map<String, String> = emptyMap(),
        allowMemoryWrite: Boolean = true,
    ): Boolean {
        val turnMetrics = TurnMetricsAccumulator(turnStartedAt = clock())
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
                memoryOnlyContent = memoryOnlyContent,
                allowMemoryWrite = allowMemoryWrite,
                metrics = turnMetrics,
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
        memoryOnlyContent: Map<String, String> = emptyMap(),
        allowMemoryWrite: Boolean = true,
        metrics: TurnMetricsAccumulator,
    ): RoundSegmentOutcome {
        var round = startRound
        val toolSpecs = tools.specs()
        while (round < startRound + roundBudget) {
            activePrefix = prefix
            activeRound = round
            val roundStartedAt = clock()
            state.update {
                it.copy(
                    streamingText = "",
                    phase = DirectorPhase.THINKING,
                    activeAssistantId = "$prefix:$round",
                    phaseStartedAt = roundStartedAt,
                    roundStartedAt = roundStartedAt,
                    tokensPerSecond = 0,
                    activeToolName = null,
                    activeToolStartedAt = 0L,
                    activeToolIndex = 0,
                    activeToolCount = 0,
                )
            }
            val provider = ProviderCatalog.require(
                ModelCatalog.resolve(agentSettings.providerId, agentSettings.modelId).providerId,
            )
            val systemPrompt = DirectorPrompt.systemPrompt(
                toolSpecs,
                tools.memorySection(latestUserQuery(work)),
                maxParallelTasks = settings.getMaxParallelTasks(),
            )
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
                clock = clock,
            )
            val roundFinishedAt = clock()
            metrics.recordUsage(
                usage = completion.usage,
                providerId = provider.id,
                modelId = agentSettings.modelId,
                atMillis = roundStartedAt,
            )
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
            completion.usage?.let { usage ->
                usage.promptTokens?.let { promptTokens ->
                    work.lastPromptTokens = promptTokens.toLong().coerceAtLeast(0)
                    contextStore.updatePromptTokens(work.lastPromptTokens)
                    val cached = usage.cachedPromptTokens
                        ?.toLong()
                        ?.takeIf { it >= 0L }
                    state.update {
                        it.copy(
                            lastPromptTokens = work.lastPromptTokens,
                            lastCachedPromptTokens = cached,
                        )
                    }
                }
            }
            val visibleContent = assistantMessage.content
            if (!visibleContent.isNullOrBlank()) {
                chat.upsertAssistantMessage(
                    id = assistantLocalId,
                    content = visibleContent,
                    status = ChatStore.STATUS_COMPLETE,
                    createdAt = assistantMessage.createdAt,
                    replyMetrics = metrics.snapshot(roundFinishedAt),
                )
            }
            state.update { it.copy(streamingText = "") }

            if (toolCalls.isEmpty()) {
                context.saveCheckpoint(work)
                maybeCompact(work, agentSettings, systemPrompt)
                return RoundSegmentOutcome(finished = true, roundsRun = round - startRound + 1)
            }

            state.update {
                it.copy(
                    phase = DirectorPhase.TOOL_CALLING,
                    phaseStartedAt = clock(),
                    tokensPerSecond = 0,
                    activeToolCount = toolCalls.size,
                )
            }
            val results = executeDirectorToolBatch(
                tools = tools,
                toolCalls = toolCalls,
                assistantLocalId = assistantLocalId,
                allowMemoryWrite = allowMemoryWrite,
                clock = clock,
                onToolStarted = { name, index, count, startedAt ->
                    state.update {
                        it.copy(
                            activeToolName = name,
                            activeToolIndex = index,
                            activeToolCount = count,
                            activeToolStartedAt = startedAt,
                        )
                    }
                },
            )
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
            state.update {
                if (it.phase != DirectorPhase.TOOL_CALLING) {
                    it
                } else {
                    it.copy(
                        phase = DirectorPhase.THINKING,
                        phaseStartedAt = clock(),
                        activeToolName = null,
                        activeToolStartedAt = 0L,
                        activeToolIndex = 0,
                        activeToolCount = 0,
                    )
                }
            }
            maybeCompact(work, agentSettings, systemPrompt)
            round++
        }
        context.saveCheckpoint(work)
        return RoundSegmentOutcome(finished = false, roundsRun = round - startRound)
    }

    private fun totalRoundBudget(): Int = maxTotalRounds.coerceAtLeast(maxRounds.coerceAtLeast(1))
}
