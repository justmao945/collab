package app.collab.director

import app.collab.FakePendingPromptDao
import app.collab.FakeNodeDataStore
import app.collab.FakeNodeGateway
import app.collab.FakeSettingsDao
import app.collab.FakeTimelineDao
import app.collab.FakeTodoDao
import app.collab.FakeTriggerDao
import app.collab.InlineTestRunner
import app.collab.data.ChatStore
import app.collab.data.ContextStore
import app.collab.data.SettingsStore
import app.collab.data.TodoStore
import app.collab.data.WorkerSummaryStore
import app.collab.db.ContextCheckpointEntity
import app.collab.db.ContextDao
import app.collab.db.ContextEventEntity
import app.collab.db.DirectorTriggerDao
import app.collab.db.DirectorTriggerEntity
import app.collab.db.PendingPromptDao
import app.collab.db.PendingPromptEntity
import app.collab.db.SettingEntity
import app.collab.db.TimelineDao
import app.collab.db.TimelineMessageEntity
import app.collab.model.AgentSettings
import app.collab.model.DEFAULT_AGENT_PROMPT
import app.collab.model.ModelCompletion
import app.collab.model.ModelDelta
import app.collab.model.ModelMessage
import app.collab.model.ModelToolCall
import app.collab.model.PairedNode
import app.collab.model.TokenUsage
import app.collab.model.ToolSpec
import app.collab.model.WorkerSummary
import app.collab.net.DirectorGateway
import app.collab.storage.JvmAesGcmCipher
import app.collab.storage.SecretBox
import java.util.concurrent.atomic.AtomicInteger
import javax.crypto.KeyGenerator
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test


class DirectorEngineRoundsTest {
    @Test
    fun complexPromptContinuesPastSixteenToolRoundsAndFinishesOnce() = runBlocking {
        val fixture = DirectorEngineFixture()
        try {
            fixture.settings.saveApiKey("director-test-key")
            val toolRounds = 18
            val kimi = ScriptedKimiGateway(
                (0 until toolRounds).map { directorRoundsToolCompletion(it) } +
                    ModelCompletion(
                        content = "Audited all 18 modules and summarized the findings.",
                        reasoning = null,
                        toolCalls = emptyList(),
                        usage = TokenUsage(promptTokens = 900, completionTokens = 25, totalTokens = 925),
                        finishReason = "stop",
                    ),
            )
            val tools = fixture.tools(kimi)
            // Production round parameters: the old 16-round stop must no longer cut the task off.
            val engine = fixture.engine(kimi, tools)
            val promptId = ChatStore.newPromptId()
            fixture.chat.appendUserPrompt(promptId, "Audit every module and summarize")
            engine.enqueuePrompt(promptId)
            awaitPromptDone(engine, fixture, promptId)

            // Every model call of the 18 tool rounds plus the final answer happened.
            assertEquals(19, kimi.requests.size)
            assertEquals(ChatStore.PROMPT_DONE, fixture.pendingDao.getById(promptId)?.status)
            assertFalse(engine.state.value.active)

            val timeline = fixture.chat.timeline()
            val assistantRows = timeline.filter { it.role == "assistant" }
            assertEquals(1, assistantRows.size)
            assertEquals(
                "Audited all 18 modules and summarized the findings.",
                assistantRows.single().content,
            )
            assertEquals(ChatStore.STATUS_COMPLETE, assistantRows.single().status)
            assertEquals(1, timeline.count { it.role == "user" })
            assertTrue(
                "the old 16-round stop must not terminate work",
                timeline.none { it.content.contains("Stopped after") },
            )
            assertTrue(timeline.none { it.status == ChatStore.STATUS_ERROR })
            assertEquals(null, fixture.chat.getMessage("error:$promptId"))

            // Continuation replays the persisted context: the prompt is never duplicated and the
            // round after the 16-round boundary already carries 16 tool exchanges.
            kimi.requests.forEachIndexed { index, (_, messages, _) ->
                assertEquals(
                    "round $index must carry the original prompt exactly once",
                    1,
                    messages.count { it.jsonObject["role"]?.jsonPrimitive?.content == "user" },
                )
            }
            val resumed = kimi.requests[16].second
            assertEquals(
                16,
                resumed.count { it.jsonObject["role"]?.jsonPrimitive?.content == "assistant" },
            )
            assertEquals(
                16,
                resumed.count { it.jsonObject["role"]?.jsonPrimitive?.content == "tool" },
            )

            val loaded = fixture.context.load()
            assertEquals(0, loaded.eventCount)
            assertEquals(1, loaded.messages.count { it.localId == "prompt:$promptId" })
            assertEquals(
                (0..18).map { "assistant:$promptId:$it" },
                loaded.messages.mapNotNull { it.localId }
                    .filter { it.startsWith("assistant:$promptId:") },
            )
            assertEquals(18, loaded.messages.count { it.role == "tool" })
            assertEquals(900L, loaded.lastPromptTokens)
        } finally {
            fixture.close()
        }
    }

    @Test
    fun workerCompletionContinuesPastSixteenToolRoundsAndConsumesTriggerOnce() = runBlocking {
        val fixture = DirectorEngineFixture()
        val recoveryScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            fixture.settings.saveApiKey("director-test-key")
            val toolRounds = 17
            val kimi = ScriptedKimiGateway(
                (0 until toolRounds).map { directorRoundsToolCompletion(it) } +
                    ModelCompletion(
                        content = "Worker output reviewed and reported.",
                        reasoning = null,
                        toolCalls = emptyList(),
                        usage = TokenUsage(promptTokens = 700, completionTokens = 15, totalTokens = 715),
                        finishReason = "stop",
                    ),
            )
            val tools = fixture.tools(kimi)
            val engine = fixture.engine(kimi, tools)
            val worker = WorkerSummary(
                id = "w-long",
                projectId = "p1",
                profileId = "prof-1",
                name = "Builder",
                status = "idle",
                turn = 2,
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

            assertEquals(18, kimi.requests.size)
            val consumedAt = fixture.triggerDao.get(key)?.consumedAt
            assertNotNull("worker trigger must be consumed", consumedAt)
            val timeline = fixture.chat.timeline()
            assertEquals(1, timeline.count { it.role == "assistant" })
            assertTrue(timeline.any { it.content == "Worker output reviewed and reported." })
            assertTrue(timeline.none { it.content.contains("Stopped after") })
            assertTrue(timeline.none { it.status == ChatStore.STATUS_ERROR })
            assertEquals(null, fixture.chat.getMessage("error:worker:$key"))

            val loaded = fixture.context.load()
            assertEquals(0, loaded.eventCount)
            assertEquals(1, loaded.messages.count { it.localId == "worker_done:$key" })
            assertEquals(
                (0..17).map { "assistant:worker:$key:$it" },
                loaded.messages.mapNotNull { it.localId }
                    .filter { it.startsWith("assistant:worker:$key:") },
            )
            kimi.requests.forEachIndexed { index, (_, messages, _) ->
                assertEquals(
                    "round $index must carry the worker_done event exactly once",
                    1,
                    messages.count { it.jsonObject["role"]?.jsonPrimitive?.content == "user" },
                )
            }
            assertEquals(
                17,
                kimi.requests[17].second
                    .count { it.jsonObject["role"]?.jsonPrimitive?.content == "assistant" },
            )

            // A restart/recovery pass must not re-run the consumed trigger or rewrite its stamp.
            val probe = RecoveryProbeKimiGateway()
            val restarted = fixture.engineIn(recoveryScope, probe, fixture.tools(probe))
            restarted.startRecovery()
            assertTrue(
                "consumed trigger must not be re-enqueued by recovery",
                withTimeoutOrNull(300) {
                    probe.started.await()
                    true
                } == null,
            )
            assertEquals(0, probe.requestCount.get())
            assertEquals(consumedAt, fixture.triggerDao.get(key)?.consumedAt)
            assertEquals(1, fixture.chat.timeline().count { it.role == "assistant" })
        } finally {
            recoveryScope.cancel()
            fixture.close()
        }
    }

    @Test
    fun exhaustedOverallRoundGuardReportsTerminalErrorAndConsumesTriggerOnce() = runBlocking {
        val fixture = DirectorEngineFixture()
        try {
            fixture.settings.saveApiKey("director-test-key")
            val guardRounds = 7
            // Far more scripted tool rounds than the guard allows: the run must stop at the guard.
            val kimi = ScriptedKimiGateway((0 until 20).map { directorRoundsToolCompletion(it) })
            val tools = fixture.tools(kimi)
            val engine = fixture.engineWithBudget(
                gateway = kimi,
                tools = tools,
                maxRounds = 3,
                maxTotalRounds = guardRounds,
            )
            val promptId = ChatStore.newPromptId()
            fixture.chat.appendUserPrompt(promptId, "Keep iterating forever")
            engine.enqueuePrompt(promptId)
            awaitPromptDone(engine, fixture, promptId)

            assertEquals(guardRounds, kimi.requests.size)
            val error = fixture.chat.getMessage("error:$promptId")
            assertNotNull("round guard exhaustion must surface a terminal error", error)
            assertEquals(ChatStore.STATUS_ERROR, error!!.status)
            assertEquals("Stopped after $guardRounds tool rounds.", error.content)
            assertEquals(ChatStore.PROMPT_DONE, fixture.pendingDao.getById(promptId)?.status)
            assertTrue(
                fixture.chat.timeline().none {
                    it.role == "assistant" && it.status == ChatStore.STATUS_COMPLETE
                },
            )

            // The same guard bounds a worker completion and consumes its trigger once.
            val worker = WorkerSummary(
                id = "w-guard",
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
            assertEquals(guardRounds * 2, kimi.requests.size)
            val workerError = fixture.chat.getMessage("error:worker:$key")
            assertNotNull("worker round guard exhaustion must surface a terminal error", workerError)
            assertEquals(ChatStore.STATUS_ERROR, workerError!!.status)
            assertEquals("Stopped after $guardRounds tool rounds.", workerError.content)
            assertNotNull(fixture.triggerDao.get(key)?.consumedAt)
            assertTrue(
                fixture.chat.timeline().none {
                    it.role == "assistant" && it.status == ChatStore.STATUS_COMPLETE
                },
            )
        } finally {
            fixture.close()
        }
    }
}
