package app.collab.director

import app.collab.data.SettingsStore
import app.collab.model.AgentSettings
import app.collab.model.ModelCompletion
import app.collab.model.ToolSpec
import app.collab.net.DirectorGateway
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonArray
import kotlin.math.roundToInt

/** Runs one streaming provider round, coalescing visible answer text and live token speed. */
internal suspend fun streamDirectorRound(
    gateway: DirectorGateway,
    settings: SettingsStore,
    state: MutableStateFlow<DirectorState>,
    agentSettings: AgentSettings,
    apiKey: String,
    messages: JsonArray,
    tools: List<ToolSpec>,
    clock: () -> Long = System::currentTimeMillis,
): ModelCompletion = coroutineScope {
    val buffer = StreamBuffer()
    var text = ""
    var tokenUnits = 0L
    var speed = 0
    val startedNs = System.nanoTime()
    var lastSpeedSampleNs = startedNs

    fun currentSpeed(): Int {
        val elapsedMs = ((System.nanoTime() - startedNs) / 1_000_000L).coerceAtLeast(1L)
        return ((tokenUnits * 1000.0 / 4.0) / elapsedMs).roundToInt().coerceAtLeast(0)
    }

    val flushJob = launch {
        while (isActive) {
            delay(DirectorEngine.STREAM_COALESCE_MS)
            val contentDelta = buffer.drain()
            tokenUnits += buffer.drainTokens()
            val nowNs = System.nanoTime()
            val sampleSpeed = nowNs - lastSpeedSampleNs >= 500_000_000L
            if (sampleSpeed) {
                lastSpeedSampleNs = nowNs
                speed = currentSpeed()
            }
            if (contentDelta.isNotEmpty() || sampleSpeed) {
                if (contentDelta.isNotEmpty()) text += contentDelta
                val nowMs = clock()
                state.update {
                    val nextPhase = if (contentDelta.isNotEmpty()) DirectorPhase.RESPONDING else it.phase
                    val phaseChanged = nextPhase != it.phase
                    if (it.streamingText == text && it.phase == nextPhase && it.tokensPerSecond == speed) {
                        it
                    } else {
                        it.copy(
                            streamingText = text,
                            phase = nextPhase,
                            phaseStartedAt = if (phaseChanged) nowMs else it.phaseStartedAt,
                            tokensPerSecond = speed,
                        )
                    }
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
        // Stop and join the flush loop before the final drain. Otherwise a flush already past
        // its delay could race with this final update on the shared text accumulator.
        withContext(NonCancellable) {
            flushJob.cancelAndJoin()
            val contentDelta = buffer.drain()
            tokenUnits += buffer.drainTokens()
            if (contentDelta.isNotEmpty() || tokenUnits > 0L) {
                text += contentDelta
                speed = currentSpeed()
                val nowMs = clock()
                state.update {
                    val phaseChanged = contentDelta.isNotEmpty() && it.phase != DirectorPhase.RESPONDING
                    it.copy(
                        streamingText = text,
                        phase = if (contentDelta.isNotEmpty()) DirectorPhase.RESPONDING else it.phase,
                        phaseStartedAt = if (phaseChanged) nowMs else it.phaseStartedAt,
                        tokensPerSecond = speed,
                    )
                }
            }
        }
    }
}
