package app.collab.director

import app.collab.data.ChatStore
import app.collab.data.ContextStore
import app.collab.model.AgentSettings
import app.collab.model.ModelMessage
import app.collab.model.ModelToolCall

/** Checkpoint/repair/compaction operations shared by the Director's trigger paths. */
internal class DirectorContextBuffer(
    private val chat: ChatStore,
    private val contextStore: ContextStore,
    private val clock: () -> Long,
) {
    suspend fun load(): WorkingContext {
        val loaded = contextStore.loadRepairedAndPersist()
        return WorkingContext(
            messages = loaded.messages.toMutableList(),
            digest = loaded.digest,
            lastPromptTokens = loaded.lastPromptTokens,
        )
    }

    suspend fun repairContext() {
        contextStore.loadRepairedAndPersist()
    }

    suspend fun appendIfAbsent(work: WorkingContext, message: ModelMessage) {
        val localId = message.localId
        if (localId != null && work.messages.any { it.localId == localId }) return
        if (contextStore.append(message)) {
            work.messages += message
        }
    }

    suspend fun appendCanonical(work: WorkingContext, message: ModelMessage) {
        val localId = message.localId
        if (localId != null && work.messages.any { it.localId == localId }) return
        if (contextStore.append(message)) {
            work.messages += message
        }
    }

    suspend fun saveCheckpoint(work: WorkingContext) {
        contextStore.saveCheckpoint(
            messages = work.messages,
            digest = work.digest,
            lastPromptTokens = work.lastPromptTokens,
        )
    }

    suspend fun maybeCompact(
        work: WorkingContext,
        agentSettings: AgentSettings,
        systemPrompt: String,
        onCompacted: () -> Unit = {},
    ) {
        val threshold = agentSettings.thresholdTokens
        val systemTokens = ContextCompactor.estimateTextTokens(systemPrompt).toLong()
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
        onCompacted()
    }

    fun findFinalAssistant(messages: List<ModelMessage>, prefix: String): ModelMessage? {
        return messages.lastOrNull { message ->
            message.role == "assistant" &&
                message.toolCalls.isEmpty() &&
                (!message.content.isNullOrBlank() || !message.reasoningContent.isNullOrBlank()) &&
                message.localId?.startsWith("$prefix:") == true
        }
    }

    suspend fun persistExistingFinal(message: ModelMessage) {
        val id = message.localId ?: return
        val content = message.content
        // Reasoning-only finals have no visible answer row; never fabricate a blank timeline row.
        if (content.isNullOrBlank()) return
        chat.upsertAssistantMessage(
            id = id,
            content = content,
            status = ChatStore.STATUS_COMPLETE,
            createdAt = message.createdAt.takeIf { it > 0 } ?: clock(),
        )
    }

    fun nextRound(messages: List<ModelMessage>, prefix: String): Int {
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

    fun normalizeToolCalls(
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
}
