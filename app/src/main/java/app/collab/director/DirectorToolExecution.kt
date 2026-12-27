package app.collab.director

import app.collab.model.ModelToolCall
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.supervisorScope
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/**
 * Launches all tool calls of one assistant message concurrently. A [supervisorScope] keeps an
 * unexpected failure in one call from cancelling its siblings, while cancellation of the Director
 * round cancels every in-flight tool. Results preserve the original call order.
 */
internal suspend fun executeDirectorToolBatch(
    tools: DirectorTools,
    toolCalls: List<ModelToolCall>,
    assistantLocalId: String,
): List<String> = supervisorScope {
    toolCalls.map { call ->
        async {
            try {
                tools.execute(call, assistantLocalId)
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
    }.awaitAll()
}
