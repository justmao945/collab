package app.collab.director

import app.collab.data.SettingsStore
import app.collab.model.AgentSettings
import app.collab.model.ModelCompletion
import app.collab.model.ToolSpec
import app.collab.net.DirectorGateway
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.serialization.json.JsonArray

/** Runs one streaming provider round and coalesces visible answer deltas into DirectorState. */
internal suspend fun streamDirectorRound(
    gateway: DirectorGateway,
    settings: SettingsStore,
    state: MutableStateFlow<DirectorState>,
    agentSettings: AgentSettings,
    apiKey: String,
    messages: JsonArray,
    tools: List<ToolSpec>,
): ModelCompletion = coroutineScope {
    val buffer = StreamBuffer()
    var text = ""
    val flushJob = launch {
        while (isActive) {
            delay(DirectorEngine.STREAM_COALESCE_MS)
            val contentDelta = buffer.drain()
            if (contentDelta.isNotEmpty()) {
                text += contentDelta
                state.update {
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
            state.update {
                it.copy(streamingText = text, phase = DirectorPhase.RESPONDING)
            }
        }
    }
}
