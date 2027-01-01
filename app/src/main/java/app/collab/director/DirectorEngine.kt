package app.collab.director

import app.collab.data.ChatStore
import app.collab.data.ContextStore
import app.collab.data.ScheduleStore
import app.collab.data.SettingsStore
import app.collab.model.WorkerSummary
import app.collab.net.DirectorGateway
import app.collab.net.NodeJson
import app.collab.schedule.ScheduleEntry
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.serialization.encodeToString

/**
 * The single serialized Director. Triggers (user prompts, scheduled prompts, worker completion
 * events) are queued one at a time. The selected provider runs rounds with strict native tools,
 * repairs incomplete tool calls on cancellation/crash, persists encrypted context checkpoints/event
 * tails, and never writes to the database per streamed token.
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
    private val schedules: ScheduleStore = tools.schedules,
) {
    private val _state = MutableStateFlow(DirectorState())
    val state: StateFlow<DirectorState> = _state.asStateFlow()
    private val memoryMaintenance = MemoryMaintenance(settings, tools.memory, gateway, clock)
    private val processor = DirectorTriggerProcessor(
        chat = chat,
        contextStore = contextStore,
        settings = settings,
        tools = tools,
        gateway = gateway,
        clock = clock,
        maxRounds = maxRounds,
        maxTotalRounds = maxTotalRounds,
        schedules = schedules,
        state = _state,
        memoryMaintenance = memoryMaintenance,
        backgroundScope = scope,
    )

    private val channel = Channel<DirectorTrigger>(Channel.UNLIMITED)
    private val counterLock = Any()
    private var pendingCount = 0
    @Volatile
    private var triggerGeneration = 0L
    @Volatile
    private var currentJob: Job? = null
    private var consumerJob: Job? = null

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

    /**
     * Entry point for scheduled tasks (called by a periodic worker after [ScheduleStore.due]).
     * Creates a pending prompt with the "(定时任务 <name>)" prefix and schedule badge, marks the
     * schedule as started (lastRunAt/nextRunAt) and enqueues the serialized trigger.
     */
    suspend fun runScheduledPrompt(scheduleId: String): Boolean {
        val schedule = schedules.get(scheduleId) ?: return false
        if (!schedule.enabled) return false
        val now = clock()
        val promptId = ChatStore.newPromptId()
        val text = "$SCHEDULED_PROMPT_PREFIX${schedule.name})\n\n${schedule.prompt}"
        chat.appendScheduledPrompt(promptId, text, schedule.id, schedule.name)
        schedules.markStarted(schedule.id, now)
        enqueue(DirectorTrigger.Prompt(promptId, triggerGeneration))
        return true
    }

    suspend fun onWorkerCompletion(worker: WorkerSummary) {
        // One wake per worker execution/completion identity (turn + terminal status), never keyed on
        // mutable timestamps. The durable trigger stores summary-only JSON, never output content.
        val key = "worker_done:${worker.id}:${worker.turn}:${worker.status}"
        val payload = runCatching {
            NodeJson.encodeToString(WorkerSummary.serializer(), worker)
        }.getOrDefault("{}")
        val displayName = worker.name.takeIf { it.isNotBlank() } ?: worker.id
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
        _state.update {
            it.copy(streamingText = "", lastPromptTokens = null, lastCachedPromptTokens = null)
        }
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
        var outcome = TriggerOutcome.ERROR
        try {
            outcome = when (trigger) {
                is DirectorTrigger.Prompt -> processor.processPrompt(trigger.promptId)
                is DirectorTrigger.WorkerDone -> processor.processWorkerDone(trigger.key, trigger.workerId)
            }
        } catch (e: CancellationException) {
            handleDirectorCancellation(
                trigger = trigger,
                chat = chat,
                contextStore = contextStore,
                state = _state,
                activePrefix = processor.activePrefix,
                activeRound = processor.activeRound,
                clock = clock,
            )
            recordScheduleOutcome(trigger, ScheduleEntry.STATUS_STOPPED)
            throw e
        } catch (e: Exception) {
            handleDirectorFailure(trigger, chat, contextStore, clock, e)
            outcome = TriggerOutcome.ERROR
        } finally {
            _state.update {
                it.copy(
                    running = false,
                    streamingText = "",
                    phase = DirectorPhase.THINKING,
                    activeAssistantId = null,
                )
            }
        }
        recordScheduleOutcome(
            trigger,
            if (outcome == TriggerOutcome.SUCCESS) {
                ScheduleEntry.STATUS_SUCCESS
            } else {
                ScheduleEntry.STATUS_ERROR
            },
        )
    }

    private suspend fun recordScheduleOutcome(trigger: DirectorTrigger, status: String) {
        val promptId = (trigger as? DirectorTrigger.Prompt)?.promptId ?: return
        val scheduleId = runCatching { chat.scheduleIdForPrompt(promptId) }.getOrNull() ?: return
        val report = scheduleRunReport(promptId, status)
        withContext(NonCancellable) {
            runCatching { schedules.markStatus(scheduleId, status, report) }
        }
    }

    /** Captures the final assistant text or bounded error/partial text for the schedule card. */
    private suspend fun scheduleRunReport(promptId: String, status: String): String? {
        val rows = runCatching { chat.timeline() }.getOrNull().orEmpty()
        val assistant = rows.lastOrNull { row ->
            row.role == ChatStore.ROLE_ASSISTANT &&
                row.content.isNotBlank() &&
                (row.id.startsWith("assistant:$promptId:") ||
                    row.id.startsWith("stopped:assistant:$promptId:"))
        }
        val error = rows.lastOrNull { row ->
            row.id == "error:$promptId" && row.content.isNotBlank()
        }
        val text = when (status) {
            ScheduleEntry.STATUS_ERROR -> error?.content ?: assistant?.content
            else -> assistant?.content ?: error?.content
        }.orEmpty().trim()
        return text.takeIf { it.isNotEmpty() }?.take(ScheduleEntry.MAX_REPORT_CHARS)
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
        const val SCHEDULED_PROMPT_PREFIX = "(定时任务 "
    }
}
