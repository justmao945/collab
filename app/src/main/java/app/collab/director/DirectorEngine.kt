package app.collab.director

import app.collab.data.ChatStore
import app.collab.data.ContextStore
import app.collab.data.SettingsStore
import app.collab.model.WorkerSummary
import app.collab.net.DirectorGateway
import app.collab.net.NodeJson
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.serialization.encodeToString

/**
 * The single serialized Director. Triggers (user prompts and worker completion events) are
 * queued one at a time. The selected provider runs rounds with strict native tools, repairs
 * incomplete tool calls on cancellation/crash, persists encrypted context checkpoints/event tails,
 * and never writes to the database per streamed token. Scheduled tasks run separately through
 * `ScheduledTaskAgent` and never enter this queue.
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
    memoryMaintenance: MemoryMaintenance? = null,
) {
    private val _state = MutableStateFlow(DirectorState())
    val state: StateFlow<DirectorState> = _state.asStateFlow()
    private val maintenance: MemoryMaintenance =
        memoryMaintenance ?: MemoryMaintenance(settings, tools.memory, gateway, clock)
    private val processor = DirectorTriggerProcessor(
        chat = chat,
        contextStore = contextStore,
        settings = settings,
        tools = tools,
        gateway = gateway,
        clock = clock,
        maxRounds = maxRounds,
        maxTotalRounds = maxTotalRounds,
        state = _state,
        memoryMaintenance = maintenance,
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
        try {
            when (trigger) {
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
            throw e
        } catch (e: Exception) {
            handleDirectorFailure(trigger, chat, contextStore, clock, e)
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
