package app.collab.director

import app.collab.TEST_CHANNEL_KEY
import app.collab.testLanEndpoint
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
import app.collab.model.ModelCompletion
import app.collab.model.ModelToolCall
import app.collab.model.PairedNode
import app.collab.model.TokenUsage
import app.collab.model.WorkerSummary
import app.collab.storage.JvmAesGcmCipher
import app.collab.storage.SecretBox
import javax.crypto.KeyGenerator
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class DirectorEngineTest {
    @Test
    fun directorExecutesNativeToolReplaysToolTurnsAndResetPreservesVisibleState() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            val timelineDao = FakeTimelineDao()
            val pendingDao = FakePendingPromptDao()
            val triggerDao = FakeTriggerDao()
            val contextDao = EngineFakeContextDao()
            val chat = ChatStore(timelineDao, pendingDao, triggerDao, InlineTestRunner) { 100L }
            val context = ContextStore(contextDao, InlineTestRunner) { 100L }
            val settingsDao = FakeSettingsDao()
            val keyGen = KeyGenerator.getInstance("AES").apply { init(256) }
            val settings = SettingsStore(settingsDao, SecretBox(JvmAesGcmCipher(keyGen.generateKey())))
            settings.saveApiKey("director-test-key")
            val todos = TodoStore(FakeTodoDao()) { 100L }
            val nodeData = FakeNodeDataStore(paired = null)
            val nodeGateway = FakeNodeGateway()
            val kimi = ScriptedKimiGateway(
                listOf(
                    ModelCompletion(
                        content = null,
                        reasoning = "I will add the to-do first.",
                        toolCalls = listOf(
                            ModelToolCall(
                                id = "call_write_1",
                                name = "todo",
                                arguments = """{"action":"add","text":"Director Plan"}""",
                            ),
                        ),
                        usage = TokenUsage(
                            promptTokens = 100,
                            completionTokens = 20,
                            totalTokens = 120,
                            cachedPromptTokens = 80,
                        ),
                        finishReason = "tool_calls",
                    ),
                    ModelCompletion(
                        content = "Added **Director Plan**.",
                        reasoning = null,
                        toolCalls = emptyList(),
                        usage = TokenUsage(
                            promptTokens = 180,
                            completionTokens = 15,
                            totalTokens = 195,
                            cachedPromptTokens = 120,
                        ),
                        finishReason = "stop",
                    ),
                ),
            )
            val tools = DirectorTools(
                todos = todos,
                settings = settings,
                memory = testMemoryStore(settings, { 100L }),
                cache = nodeData,
                workers = WorkerSummaryStore(),
                gateway = nodeGateway,
                directorGateway = kimi,
                chat = chat,
                clock = { 100L },
            )
            val engine = DirectorEngine(
                scope = scope,
                chat = chat,
                contextStore = context,
                settings = settings,
                tools = tools,
                gateway = kimi,
                clock = { 100L },
            )
            val promptId = ChatStore.newPromptId()
            chat.appendUserPrompt(promptId, "Add a plan to-do")
            engine.enqueuePrompt(promptId)

            withTimeout(10_000) {
                while (pendingDao.getById(promptId)?.status != ChatStore.PROMPT_DONE ||
                    engine.state.value.running
                ) {
                    delay(10)
                }
            }

            assertEquals(2, kimi.requests.size)
            val toolsSeen = kimi.requests.first().third
            assertEquals(tools.toolNames, toolsSeen.map { it.name }.toSet())
            assertEquals("max", kimi.efforts.first())

            // The second Kimi request replays the tool-only assistant turn with content:null and reasoning_content.
            val secondMessages = kimi.requests[1].second
            val assistantWire = secondMessages.first { element ->
                val obj = element.jsonObject
                obj["role"]?.jsonPrimitive?.content == "assistant" &&
                    obj.containsKey("tool_calls")
            }.jsonObject
            assertTrue(assistantWire.containsKey("content"))
            assertEquals(JsonNull, assistantWire["content"])
            assertEquals(
                "I will add the to-do first.",
                assistantWire["reasoning_content"]?.jsonPrimitive?.content,
            )
            val toolWire = secondMessages.first { element ->
                element.jsonObject["role"]?.jsonPrimitive?.content == "tool"
            }.jsonObject
            assertEquals("call_write_1", toolWire["tool_call_id"]?.jsonPrimitive?.content)
            assertTrue(toolWire["content"]!!.jsonPrimitive.content.contains("Director Plan"))

            val todo = todos.list().single()
            assertEquals("Director Plan", todo.text)
            assertFalse(todo.done)
            val timeline = chat.timeline()
            assertEquals(2, timeline.size)
            assertTrue(timeline.any { it.role == "user" && it.content == "Add a plan to-do" })
            assertTrue(timeline.any { it.role == "assistant" && it.content == "Added **Director Plan**." })

            val checkpoint = context.load()
            assertTrue("round checkpoint should clear event tail", checkpoint.eventCount == 0)
            assertEquals(180L, checkpoint.lastPromptTokens)
            assertEquals(180L, engine.state.value.lastPromptTokens)
            assertEquals(120L, engine.state.value.lastCachedPromptTokens)
            val roles = checkpoint.messages.map { it.role }
            assertEquals(listOf("user", "assistant", "tool", "assistant"), roles)
            val toolCallTurn = checkpoint.messages[1]
            assertEquals("I will add the to-do first.", toolCallTurn.reasoningContent)
            assertEquals("call_write_1", toolCallTurn.toolCalls.single().id)
            assertTrue(checkpoint.messages[2].content!!.contains("Director Plan"))

            // Explicit context reset preserves visible timeline, to-dos and profiles/workers/pairing stores.
            engine.resetContext()
            assertNull(engine.state.value.lastPromptTokens)
            assertNull(engine.state.value.lastCachedPromptTokens)
            assertTrue(context.load().messages.isEmpty())
            assertEquals(timeline.map { it.id }, chat.timeline().map { it.id })
            assertEquals(todo, todos.list().single())
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun workerCompletionWakesSerializedDirectorOnceWithDedupe() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            val timelineDao = FakeTimelineDao()
            val pendingDao = FakePendingPromptDao()
            val triggerDao = FakeTriggerDao()
            val chat = ChatStore(timelineDao, pendingDao, triggerDao, InlineTestRunner) { 10L }
            val context = ContextStore(EngineFakeContextDao(), InlineTestRunner) { 10L }
            val settings = SettingsStore(
                FakeSettingsDao(),
                SecretBox(JvmAesGcmCipher(KeyGenerator.getInstance("AES").apply { init(256) }.generateKey())),
            )
            settings.saveApiKey("key")
            val kimi = ScriptedKimiGateway(
                listOf(
                    ModelCompletion(
                        content = "Worker finished the task.",
                        reasoning = null,
                        toolCalls = emptyList(),
                        usage = TokenUsage(promptTokens = 30, completionTokens = 5, totalTokens = 35),
                        finishReason = "stop",
                    ),
                    ModelCompletion(
                        content = "Second turn finished.",
                        reasoning = null,
                        toolCalls = emptyList(),
                        usage = TokenUsage(promptTokens = 40, completionTokens = 5, totalTokens = 45),
                        finishReason = "stop",
                    ),
                ),
            )
            val tools = DirectorTools(
                todos = TodoStore(FakeTodoDao()) { 10L },
                settings = settings,
                memory = testMemoryStore(settings, { 100L }),
                cache = FakeNodeDataStore(paired = null),
                workers = WorkerSummaryStore(),
                gateway = FakeNodeGateway(),
                directorGateway = kimi,
                chat = chat,
                clock = { 10L },
            )
            val engine = DirectorEngine(
                scope = scope,
                chat = chat,
                contextStore = context,
                settings = settings,
                tools = tools,
                gateway = kimi,
                clock = { 10L },
            )
            val worker = WorkerSummary(
                id = "w-complete",
                projectId = "p1",
                profileId = "prof-1",
                name = "Builder",
                status = "idle",
                turn = 0,
                createdAt = 1000,
                updatedAt = 2000,
                elapsedMs = 3000,
                counts = app.collab.model.WorkerCounts(changedFiles = 2, testEvidence = 1),
            )
            engine.onWorkerCompletion(worker)
            engine.onWorkerCompletion(worker)
            // Same completion identity with changed updatedAt/error must not wake again.
            engine.onWorkerCompletion(
                worker.copy(updatedAt = 2500, error = "Changed error"),
            )
            withTimeout(5_000) {
                while (engine.state.value.running || engine.state.value.pendingTriggers > 0) {
                    delay(10)
                }
            }
            delay(50)
            assertEquals(1, kimi.requests.size)
            assertEquals(1, chat.timeline().count { it.role == "assistant" })
            assertTrue(chat.timeline().any { it.content == "Worker finished the task." })
            val key = "worker_done:w-complete:0:idle"
            assertNotNull(triggerDao.get(key))
            assertNotNull(triggerDao.get(key)?.consumedAt)
            val payload = triggerDao.get(key)!!.payloadJson
            assertFalse("trigger payload must not carry removed output fields", payload.contains("result"))
            assertTrue(payload.contains("\"counts\""))
            assertTrue(context.load().messages.any { it.localId == "worker_done:$key" })
            assertFalse(context.load().messages.any { it.content?.contains("All tests pass") == true })

            // A genuinely later completed turn wakes once more; duplicates of that turn do not.
            val secondTurn = worker.copy(turn = 1, updatedAt = 3000)
            engine.onWorkerCompletion(secondTurn)
            engine.onWorkerCompletion(secondTurn.copy(updatedAt = 3500))
            withTimeout(5_000) {
                while (engine.state.value.running || engine.state.value.pendingTriggers > 0) {
                    delay(10)
                }
            }
            delay(50)
            assertEquals(2, kimi.requests.size)
            assertEquals(2, chat.timeline().count { it.role == "assistant" })
            assertTrue(chat.timeline().any { it.content == "Second turn finished." })
            val secondKey = "worker_done:w-complete:1:idle"
            assertNotNull(triggerDao.get(secondKey))
            assertNotNull(triggerDao.get(secondKey)?.consumedAt)
            assertTrue(context.load().messages.any { it.localId == "worker_done:$secondKey" })
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun cancellingWhileTaskCancelAwaitsConfirmationDoesNotAbortAndRepairsContext() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            val timelineDao = FakeTimelineDao()
            val pendingDao = FakePendingPromptDao()
            val chat = ChatStore(timelineDao, pendingDao, FakeTriggerDao(), InlineTestRunner) { 100L }
            val contextDao = EngineFakeContextDao()
            val context = ContextStore(contextDao, InlineTestRunner) { 100L }
            val settings = SettingsStore(
                FakeSettingsDao(),
                SecretBox(JvmAesGcmCipher(KeyGenerator.getInstance("AES").apply { init(256) }.generateKey())),
            )
            settings.saveApiKey("key")
            val worker = WorkerSummary(
                id = "w-cancel",
                projectId = "p1",
                profileId = "prof-1",
                name = "Builder",
                status = "running",
                turn = 1,
                createdAt = 1000,
                updatedAt = 2000,
            )
            val nodeData = FakeNodeDataStore(
                paired = PairedNode(
                    nodeId = "node-1",
                    key = TEST_CHANNEL_KEY,
                    endpoints = listOf(testLanEndpoint("collab.example", 7443)),

                    nodeName = "Test",
                    deviceId = "device-1",
                    token = "token-1",
                    pairedAt = 1,
                ),
            )
            val workerStore = WorkerSummaryStore().apply { replaceAuthoritative("node-1", listOf(worker)) }
            val gateway = FakeNodeGateway().apply { workers = listOf(worker) }
            val confirmation = TaskCancelConfirmationCoordinator()
            val kimi = ScriptedKimiGateway(
                listOf(
                    ModelCompletion(
                        content = null,
                        reasoning = "Need the user to confirm cancelling the worker.",
                        toolCalls = listOf(
                            ModelToolCall(
                                id = "call_cancel_1",
                                name = "task",
                                arguments = """{"action":"cancel","workerId":"w-cancel"}""",
                            ),
                        ),
                        usage = null,
                        finishReason = "tool_calls",
                    ),
                ),
            )
            val tools = DirectorTools(
                todos = TodoStore(FakeTodoDao()) { 100L },
                settings = settings,
                memory = testMemoryStore(settings, { 100L }),
                cache = nodeData,
                workers = workerStore,
                gateway = gateway,
                directorGateway = kimi,
                chat = chat,
                clock = { 100L },
                cancelConfirmation = confirmation,
            )
            val engine = DirectorEngine(
                scope = scope,
                chat = chat,
                contextStore = context,
                settings = settings,
                tools = tools,
                gateway = kimi,
                clock = { 100L },
            )
            val promptId = ChatStore.newPromptId()
            chat.appendUserPrompt(promptId, "Please stop the worker")
            engine.enqueuePrompt(promptId)

            val pending = withTimeout(5_000) {
                while (confirmation.pending.value == null) delay(10)
                confirmation.pending.value!!
            }
            assertEquals("Builder", pending.workerName)
            assertEquals("w-cancel", pending.workerId)
            assertTrue("abort must not run before confirm", gateway.calls.none { it.startsWith("abortWorker:") })

            // Simulates process/Director cancellation while confirmation is pending.
            engine.stopCurrent()
            withTimeout(5_000) {
                while (engine.state.value.running || engine.state.value.pendingTriggers > 0) delay(10)
            }
            assertEquals(null, confirmation.pending.value)
            assertTrue(gateway.calls.none { it.startsWith("abortWorker:") })
            assertEquals(ChatStore.PROMPT_CANCELLED, chat.getPrompt(promptId)?.status)

            // The interrupted tool call was persisted and repaired with a synthetic cancelled result.
            val loaded = context.load()
            assertEquals(0, loaded.eventCount)
            val assistantCall = loaded.messages.first { it.toolCalls.any { call -> call.id == "call_cancel_1" } }
            assertEquals("task", assistantCall.toolCalls.single().name)
            val repairedResult = loaded.messages.first { it.role == "tool" && it.toolCallId == "call_cancel_1" }
            assertEquals(ContextRepair.CANCELLED_TOOL_RESULT, repairedResult.content)
            assertTrue(contextDao.getCheckpoint()!!.messagesJson.contains("call_cancel_1"))
        } finally {
            scope.cancel()
        }
    }

}
