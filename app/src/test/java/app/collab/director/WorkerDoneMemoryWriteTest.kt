package app.collab.director

import app.collab.data.ChatStore
import app.collab.data.MemoryStore
import app.collab.model.ModelCompletion
import app.collab.model.ModelToolCall
import app.collab.model.TokenUsage
import app.collab.model.WorkerSummary
import app.collab.net.NodeJson
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** Proves worker_done rounds reject memory write while user prompt rounds can still save memory. */
class WorkerDoneMemoryWriteTest {
    private fun completion(content: String? = null, call: ModelToolCall? = null) = ModelCompletion(
        content = content,
        reasoning = null,
        toolCalls = if (call != null) listOf(call) else emptyList(),
        usage = TokenUsage(promptTokens = 120, completionTokens = 10, totalTokens = 130),
        finishReason = if (call != null) "tool_calls" else "stop",
    )

    @Test
    fun workerDoneTurnRejectsMemoryWriteButUserTurnAllowsIt() = runBlocking {
        val fixture = DirectorEngineFixture()
        try {
            fixture.settings.saveApiKey("director-test-key")
            val kimi = ScriptedKimiGateway(
                listOf(
                    completion(
                        call = ModelToolCall(
                            id = "wc-write",
                            name = "memory",
                            arguments = """{"action":"write","key":"task-noise","value":"worker finished step"}""",
                        ),
                    ),
                    completion(content = "Worker summary only."),
                    completion(
                        call = ModelToolCall(
                            id = "up-write",
                            name = "memory",
                            arguments = """{"action":"write","key":"reply-style","value":"concise answers"}""",
                        ),
                    ),
                    completion(content = "Saved preference."),
                ),
            )
            val tools = fixture.tools(kimi)
            val engine = fixture.engine(kimi, tools)

            val worker = WorkerSummary(
                id = "w-mem-block",
                projectId = "p1",
                profileId = "prof-1",
                name = "Builder",
                status = "idle",
                turn = 0,
                createdAt = 1000,
                updatedAt = 2000,
            )
            val key = "worker_done:${worker.id}:${worker.turn}:${worker.status}"
            engine.onWorkerCompletion(worker)
            withTimeout(30_000) {
                while (
                    engine.state.value.running ||
                    engine.state.value.pendingTriggers > 0 ||
                    fixture.triggerDao.get(key)?.consumedAt == null
                ) {
                    delay(10)
                }
            }

            assertEquals("worker_done turn ran tool round + final reply", 2, kimi.requests.size)
            assertTrue("memory write must not land in Room during worker_done", tools.memory.snapshot().global.isEmpty())
            val toolResults = fixture.context.load().messages.filter { it.role == "tool" }
            val blocked = toolResults.single { it.localId.orEmpty().contains("wc-write") }
            val blockedJson = NodeJson.parseToJsonElement(blocked.content.orEmpty())
                as kotlinx.serialization.json.JsonObject
            val blockedError = blockedJson["error"]!!.jsonObject["code"]!!.jsonPrimitive.content
            assertEquals("memory_write_disabled", blockedError)

            val promptId = ChatStore.newPromptId()
            fixture.chat.appendUserPrompt(promptId, "Remember that I prefer concise answers")
            engine.enqueuePrompt(promptId)
            withTimeout(30_000) {
                while (
                    engine.state.value.running ||
                    engine.state.value.pendingTriggers > 0 ||
                    fixture.chat.getPrompt(promptId)?.status != ChatStore.PROMPT_DONE
                ) {
                    delay(10)
                }
            }

            assertEquals(4, kimi.requests.size)
            val saved = tools.memory.snapshot().global.single()
            assertEquals("reply-style", saved.key)
            assertEquals(MemoryStore.SOURCE_ASSISTANT, saved.source)
        } finally {
            fixture.close()
        }
    }
}
