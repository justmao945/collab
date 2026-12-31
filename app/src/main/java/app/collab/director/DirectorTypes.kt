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

/** Raised when one trigger exceeds its prompt+completion token budget. */
internal class TokenBudgetExceededException(used: Long, budget: Int) :
    Exception("Stopped: token budget exceeded ($used / $budget tokens).")

internal class TokenMeter(var used: Long = 0)
