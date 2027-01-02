package app.collab.director

import app.collab.model.ModelToolCall
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/**
 * Executes all tool calls of one assistant message sequentially in model order. The Director
 * allowlist contains mutating, stateful and remote-orchestration tools, so arbitrary calls are
 * never launched concurrently. Each result is recorded in the original call order; cancellation
 * stops before the next call begins, and unexpected failures become structured tool errors.
 */
internal suspend fun executeDirectorToolBatch(
    tools: DirectorTools,
    toolCalls: List<ModelToolCall>,
    assistantLocalId: String,
    allowMemoryWrite: Boolean = true,
    clock: () -> Long = System::currentTimeMillis,
    onToolStarted: (name: String, index: Int, count: Int, startedAt: Long) -> Unit = { _, _, _, _ -> },
): List<String> {
    val results = ArrayList<String>(toolCalls.size)
    for ((position, call) in toolCalls.withIndex()) {
        currentCoroutineContext().ensureActive()
        onToolStarted(call.name, position + 1, toolCalls.size, clock())
        results += try {
            tools.execute(call, assistantLocalId, allowMemoryWrite = allowMemoryWrite)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            buildJsonObject {
                put(
                    "error",
                    buildJsonObject {
                        put("code", "tool_failed")
                        put("message", (e.message ?: "Tool failed.").take(600))
                    },
                )
            }.toString()
        }
    }
    return results
}
