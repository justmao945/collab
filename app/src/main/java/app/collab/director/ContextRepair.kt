package app.collab.director

import app.collab.model.ModelMessage
import app.collab.model.ModelToolCall

data class RepairResult(
    val messages: List<ModelMessage>,
    val changed: Boolean,
    val repairedToolCalls: Int,
    val droppedOrphans: Int,
)

/**
 * Repairs canonical model context so the OpenAI-compatible provider endpoint always sees valid
 * tool call batches: orphan tool results are dropped, incomplete tool-call batches receive
 * synthetic results, and duplicate tool call ids are made unique.
 */
object ContextRepair {
    const val CANCELLED_TOOL_RESULT =
        """{"error":{"code":"cancelled","message":"Tool call did not complete."}}"""

    fun repair(input: List<ModelMessage>): RepairResult {
        val output = mutableListOf<ModelMessage>()
        var changed = false
        var repaired = 0
        var dropped = 0
        var index = 0

        while (index < input.size) {
            val message = input[index]
            when {
                message.role == "tool" -> {
                    // A tool result without an immediately preceding assistant tool-call batch.
                    dropped++
                    changed = true
                    index++
                }

                message.role == "assistant" && message.toolCalls.isNotEmpty() -> {
                    val normalizedCalls = uniqueToolCallIds(message.toolCalls)
                    val normalizedAssistant = if (normalizedCalls != message.toolCalls) {
                        changed = true
                        message.copy(toolCalls = normalizedCalls)
                    } else {
                        message
                    }
                    output += normalizedAssistant

                    // Consume the immediately following consecutive tool messages.
                    var cursor = index + 1
                    val following = mutableListOf<ModelMessage>()
                    while (cursor < input.size && input[cursor].role == "tool") {
                        following += input[cursor]
                        cursor++
                    }

                    val byCallId = linkedMapOf<String, ModelMessage>()
                    for (toolMessage in following) {
                        val callId = toolMessage.toolCallId.orEmpty()
                        if (callId.isEmpty() || byCallId.containsKey(callId)) {
                            dropped++
                            changed = true
                        } else if (normalizedCalls.none { it.id == callId }) {
                            dropped++
                            changed = true
                        } else {
                            byCallId[callId] = toolMessage
                        }
                    }

                    for (call in normalizedCalls) {
                        val existing = byCallId[call.id]
                        if (existing != null) {
                            val expectedName = call.name
                            if (existing.name.isNullOrBlank() && expectedName.isNotBlank()) {
                                output += existing.copy(name = expectedName)
                                changed = true
                            } else {
                                output += existing
                            }
                        } else {
                            output += ModelMessage(
                                localId = "repair:${normalizedAssistant.localId ?: "assistant"}:${call.id}",
                                role = "tool",
                                content = CANCELLED_TOOL_RESULT,
                                toolCallId = call.id,
                                name = call.name,
                                createdAt = normalizedAssistant.createdAt,
                            )
                            repaired++
                            changed = true
                        }
                    }
                    index = cursor
                }

                else -> {
                    if (message.role == "assistant" && message.toolCalls.isEmpty() &&
                        message.content.isNullOrEmpty() && message.reasoningContent.isNullOrEmpty()
                    ) {
                        // Completely empty assistant turn carries no information.
                        dropped++
                        changed = true
                    } else {
                        output += message
                    }
                    index++
                }
            }
        }
        return RepairResult(
            messages = output,
            changed = changed,
            repairedToolCalls = repaired,
            droppedOrphans = dropped,
        )
    }

    private fun uniqueToolCallIds(calls: List<ModelToolCall>): List<ModelToolCall> {
        val seen = mutableSetOf<String>()
        var mutated = false
        val result = calls.mapIndexed { index, call ->
            var id = call.id.trim()
            if (id.isEmpty() || seen.contains(id)) {
                var candidate = "call_${index}_${id.ifEmpty { "missing" }}"
                var suffix = 1
                while (seen.contains(candidate)) {
                    candidate = "call_${index}_${id.ifEmpty { "missing" }}_${suffix++}"
                }
                id = candidate
                mutated = true
            }
            seen += id
            if (id == call.id) call else call.copy(id = id)
        }
        return if (mutated) result else calls
    }
}
