package app.collab.director

import app.collab.model.ModelDelta
import app.collab.model.ModelMessage

enum class DirectorPhase { THINKING, RESPONDING, TOOL_CALLING }

data class DirectorState(
    val running: Boolean = false,
    val streamingText: String = "",
    val pendingTriggers: Int = 0,
    val phase: DirectorPhase = DirectorPhase.THINKING,
    /** Canonical id of the assistant round that owns the pending/streaming timeline row. */
    val activeAssistantId: String? = null,
    /** Latest real provider prompt token count, or null before any measured usage exists. */
    val lastPromptTokens: Long? = null,
    /** Cached portion of [lastPromptTokens], or null when the provider reported none. */
    val lastCachedPromptTokens: Long? = null,
    /** Wall-clock start of the current phase (epoch ms) for the per-second status timer. */
    val phaseStartedAt: Long = 0L,
    /** Wall-clock start of the active assistant round; anchors its timeline position. */
    val roundStartedAt: Long = 0L,
    /** Estimated generation speed (reasoning + content tokens/sec) for the current round. */
    val tokensPerSecond: Int = 0,
    val activeToolName: String? = null,
    val activeToolStartedAt: Long = 0L,
    val activeToolIndex: Int = 0,
    val activeToolCount: Int = 0,
) {
    /** True for the whole Director activity: pending, running or handing off between triggers. */
    val active: Boolean get() = running || pendingTriggers > 0
}

/** Compact status-line snapshot carried by the active timeline row. */
data class DirectorActivityInfo(
    val phaseStartedAt: Long = 0L,
    val tokensPerSecond: Int = 0,
    val toolName: String? = null,
    val toolStartedAt: Long = 0L,
    val toolIndex: Int = 0,
    val toolCount: Int = 0,
)

internal fun DirectorState.toActivityInfo(): DirectorActivityInfo = DirectorActivityInfo(
    phaseStartedAt = phaseStartedAt,
    tokensPerSecond = tokensPerSecond,
    toolName = activeToolName,
    toolStartedAt = activeToolStartedAt,
    toolIndex = activeToolIndex,
    toolCount = activeToolCount,
)

internal fun DirectorState.clearedActivity(running: Boolean = this.running): DirectorState = copy(
    running = running,
    streamingText = "",
    phase = DirectorPhase.THINKING,
    activeAssistantId = null,
    phaseStartedAt = 0L,
    roundStartedAt = 0L,
    tokensPerSecond = 0,
    activeToolName = null,
    activeToolStartedAt = 0L,
    activeToolIndex = 0,
    activeToolCount = 0,
)

/**
 * Thread-safe coalescing buffer between OkHttp SSE callbacks and UI state updates. Only visible
 * answer text is buffered for display; reasoning contributes only to the weighted token-speed
 * counter and is never published to the UI.
 */
class StreamBuffer {
    private val lock = Any()
    private val content = StringBuilder()
    private var generatedUnits = 0L

    fun append(delta: ModelDelta) {
        synchronized(lock) {
            if (delta.content.isNotEmpty()) content.append(delta.content)
            generatedUnits += ContextCompactor.weightedUnits(delta.content) +
                ContextCompactor.weightedUnits(delta.reasoning)
        }
    }

    fun drain(): String = synchronized(lock) {
        val c = content.toString()
        content.setLength(0)
        c
    }

    /** Drains weighted token units (4 units ≈ 1 token); CJK chars weigh 3, other chars 1. */
    fun drainTokens(): Long = synchronized(lock) {
        val units = generatedUnits
        generatedUnits = 0L
        units
    }
}

internal sealed interface DirectorTrigger {
    val generation: Long

    data class Prompt(val promptId: String, override val generation: Long) : DirectorTrigger

    data class WorkerDone(
        val key: String,
        val workerId: String,
        override val generation: Long,
    ) : DirectorTrigger
}

internal data class WorkingContext(
    var messages: MutableList<ModelMessage>,
    var digest: String?,
    var lastPromptTokens: Long,
)

internal data class RoundSegmentOutcome(val finished: Boolean, val roundsRun: Int)

internal enum class TriggerOutcome { SUCCESS, ERROR, STOPPED }
