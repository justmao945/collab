package app.collab.director

import app.collab.FakeDocumentDao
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
import app.collab.data.DocumentStore
import app.collab.data.SettingsStore
import app.collab.data.TodoStore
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
import app.collab.model.KimiCompletion
import app.collab.model.KimiDelta
import app.collab.model.KimiToolCall
import app.collab.model.ModelMessage
import app.collab.model.ModelToolCall
import app.collab.model.PairedNode
import app.collab.model.TokenUsage
import app.collab.model.ToolSpec
import app.collab.model.WorkerSnapshot
import app.collab.net.KimiGateway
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
            val documentDao = FakeDocumentDao()
            val documents = DocumentStore(documentDao, InlineTestRunner) { 100L }
            val todos = TodoStore(FakeTodoDao()) { 100L }
            val nodeData = FakeNodeDataStore(paired = null)
            val nodeGateway = FakeNodeGateway()
            val kimi = ScriptedKimiGateway(
                listOf(
                    KimiCompletion(
                        content = null,
                        reasoning = "I will create the document first.",
                        toolCalls = listOf(
                            KimiToolCall(
                                id = "call_write_1",
                                name = "document_write",
                                arguments = """{"title":"Director Plan","content":"# Plan\n- item"}""",
                            ),
                        ),
                        usage = TokenUsage(promptTokens = 100, completionTokens = 20, totalTokens = 120),
                        finishReason = "tool_calls",
                    ),
                    KimiCompletion(
                        content = "Created **Director Plan**.",
                        reasoning = null,
                        toolCalls = emptyList(),
                        usage = TokenUsage(promptTokens = 180, completionTokens = 15, totalTokens = 195),
                        finishReason = "stop",
                    ),
                ),
            )
            val tools = DirectorTools(
                todos = todos,
                documents = documents,
                settings = settings,
                cache = nodeData,
                gateway = nodeGateway,
                kimi = kimi,
                chat = chat,
                clock = { 100L },
            )
            val engine = DirectorEngine(
                scope = scope,
                chat = chat,
                contextStore = context,
                settings = settings,
                tools = tools,
                kimi = kimi,
                clock = { 100L },
            )
            val promptId = ChatStore.newPromptId()
            chat.appendUserPrompt(promptId, "Create a plan document")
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
                "I will create the document first.",
                assistantWire["reasoning_content"]?.jsonPrimitive?.content,
            )
            val toolWire = secondMessages.first { element ->
                element.jsonObject["role"]?.jsonPrimitive?.content == "tool"
            }.jsonObject
            assertEquals("call_write_1", toolWire["tool_call_id"]?.jsonPrimitive?.content)
            assertTrue(toolWire["content"]!!.jsonPrimitive.content.contains("Director Plan"))

            val doc = documents.list().single()
            assertEquals("Director Plan", doc.title)
            assertEquals(1, doc.version)
            val timeline = chat.timeline()
            assertEquals(2, timeline.size)
            assertTrue(timeline.any { it.role == "user" && it.content == "Create a plan document" })
            assertTrue(timeline.any { it.role == "assistant" && it.content == "Created **Director Plan**." })

            val checkpoint = context.load()
            assertTrue("round checkpoint should clear event tail", checkpoint.eventCount == 0)
            assertEquals(180L, checkpoint.lastPromptTokens)
            val roles = checkpoint.messages.map { it.role }
            assertEquals(listOf("user", "assistant", "tool", "assistant"), roles)
            val toolCallTurn = checkpoint.messages[1]
            assertEquals("I will create the document first.", toolCallTurn.reasoningContent)
            assertEquals("call_write_1", toolCallTurn.toolCalls.single().id)
            assertTrue(checkpoint.messages[2].content!!.contains("Director Plan"))

            // Explicit context reset preserves visible timeline, documents and profiles/workers/pairing stores.
            engine.resetContext()
            assertTrue(context.load().messages.isEmpty())
            assertEquals(timeline.map { it.id }, chat.timeline().map { it.id })
            assertNotNull(documents.get(doc.id))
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
                    KimiCompletion(
                        content = "Worker finished the task.",
                        reasoning = null,
                        toolCalls = emptyList(),
                        usage = TokenUsage(promptTokens = 30, completionTokens = 5, totalTokens = 35),
                        finishReason = "stop",
                    ),
                    KimiCompletion(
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
                documents = DocumentStore(FakeDocumentDao(), InlineTestRunner) { 10L },
                settings = settings,
                cache = FakeNodeDataStore(paired = null),
                gateway = FakeNodeGateway(),
                kimi = kimi,
                chat = chat,
                clock = { 10L },
            )
            val engine = DirectorEngine(
                scope = scope,
                chat = chat,
                contextStore = context,
                settings = settings,
                tools = tools,
                kimi = kimi,
                clock = { 10L },
            )
            val worker = WorkerSnapshot(
                id = "w-complete",
                projectId = "p1",
                profileId = "prof-1",
                name = "Builder",
                status = "idle",
                turn = 0,
                result = "All tests pass",
                createdAt = 1000,
                updatedAt = 2000,
            )
            engine.onWorkerCompletion(worker)
            engine.onWorkerCompletion(worker)
            // Same completion identity with changed updatedAt/result/error must not wake again.
            engine.onWorkerCompletion(
                worker.copy(updatedAt = 2500, result = "Changed result", error = "Changed error"),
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
            assertTrue(context.load().messages.any { it.localId == "worker_done:$key" })

            // A genuinely later completed turn wakes once more; duplicates of that turn do not.
            val secondTurn = worker.copy(turn = 1, updatedAt = 3000, result = "Second result")
            engine.onWorkerCompletion(secondTurn)
            engine.onWorkerCompletion(secondTurn.copy(updatedAt = 3500, result = "Second changed"))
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
            val worker = WorkerSnapshot(
                id = "w-cancel",
                projectId = "p1",
                profileId = "prof-1",
                name = "Builder",
                brief = "Build the feature",
                status = "running",
                turn = 1,
                createdAt = 1000,
                updatedAt = 2000,
            )
            val nodeData = FakeNodeDataStore(
                paired = PairedNode(
                    origin = "http://collab.example:7443",
                    nodeName = "Test",
                    deviceId = "device-1",
                    token = "token-1",
                    pairedAt = 1,
                ),
            )
            nodeData.workers += worker
            val gateway = FakeNodeGateway().apply { workers = listOf(worker) }
            val confirmation = TaskCancelConfirmationCoordinator()
            val kimi = ScriptedKimiGateway(
                listOf(
                    KimiCompletion(
                        content = null,
                        reasoning = "Need the user to confirm cancelling the worker.",
                        toolCalls = listOf(
                            KimiToolCall(
                                id = "call_cancel_1",
                                name = "task_cancel",
                                arguments = """{"workerId":"w-cancel"}""",
                            ),
                        ),
                        usage = null,
                        finishReason = "tool_calls",
                    ),
                ),
            )
            val tools = DirectorTools(
                todos = TodoStore(FakeTodoDao()) { 100L },
                documents = DocumentStore(FakeDocumentDao(), InlineTestRunner) { 100L },
                settings = settings,
                cache = nodeData,
                gateway = gateway,
                kimi = kimi,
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
                kimi = kimi,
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
            assertEquals("Build the feature", pending.workerBrief)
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
            assertEquals("task_cancel", assistantCall.toolCalls.single().name)
            val repairedResult = loaded.messages.first { it.role == "tool" && it.toolCallId == "call_cancel_1" }
            assertEquals(ContextRepair.CANCELLED_TOOL_RESULT, repairedResult.content)
            assertTrue(contextDao.getCheckpoint()!!.messagesJson.contains("call_cancel_1"))
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun stopWhileStreamingPersistsStoppedMessageCancelledPromptRepairAndDoesNotRequeueOnRecovery() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val recoveryScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            val timelineDao = CancellationEnforcingTimelineDao(FakeTimelineDao())
            val activePromptQueried = CompletableDeferred<Unit>()
            val pendingDao = CancellationEnforcingPendingPromptDao(FakePendingPromptDao()) {
                activePromptQueried.complete(Unit)
            }
            val triggersQueried = CompletableDeferred<Unit>()
            val triggerDao = CancellationEnforcingTriggerDao(FakeTriggerDao()) {
                triggersQueried.complete(Unit)
            }
            val contextDao = CancellationEnforcingContextDao(EngineFakeContextDao())
            val chat = ChatStore(timelineDao, pendingDao, triggerDao, InlineTestRunner) { 100L }
            val context = ContextStore(contextDao, InlineTestRunner) { 100L }
            val settings = SettingsStore(
                FakeSettingsDao(),
                SecretBox(JvmAesGcmCipher(KeyGenerator.getInstance("AES").apply { init(256) }.generateKey())),
            )
            settings.saveApiKey("key")
            val streamStarted = CompletableDeferred<Unit>()
            val partialText = "Partial answer before stop"
            val kimi = SuspendingStreamKimiGateway(partialText, streamStarted)
            val tools = DirectorTools(
                todos = TodoStore(FakeTodoDao()) { 100L },
                documents = DocumentStore(FakeDocumentDao(), InlineTestRunner) { 100L },
                settings = settings,
                cache = FakeNodeDataStore(paired = null),
                gateway = FakeNodeGateway(),
                kimi = kimi,
                chat = chat,
                clock = { 100L },
            )
            val engine = DirectorEngine(
                scope = scope,
                chat = chat,
                contextStore = context,
                settings = settings,
                tools = tools,
                kimi = kimi,
                clock = { 100L },
            )
            val promptId = ChatStore.newPromptId()
            chat.appendUserPrompt(promptId, "Give me a partial answer")
            engine.enqueuePrompt(promptId)

            withTimeout(5_000) { streamStarted.await() }
            withTimeout(5_000) {
                while (engine.state.value.streamingText != partialText) delay(5)
            }
            // Simulate an interrupted canonical tool call that must be repaired by cancellation cleanup.
            assertTrue(
                context.append(
                    ModelMessage(
                        localId = "orphan_assistant",
                        role = "assistant",
                        content = null,
                        toolCalls = listOf(
                            ModelToolCall(id = "orphan_call", name = "document_list", arguments = "{}"),
                        ),
                        createdAt = 100L,
                    ),
                ),
            )

            engine.stopCurrent()
            withTimeout(5_000) {
                while (engine.state.value.running || engine.state.value.pendingTriggers > 0) delay(5)
            }

            assertEquals(ChatStore.PROMPT_CANCELLED, pendingDao.getById(promptId)?.status)
            assertEquals(1, kimi.requestCount.get())
            val stopped = chat.timeline().firstOrNull { it.status == ChatStore.STATUS_STOPPED }
            assertNotNull("Stop must persist the partial assistant message", stopped)
            assertEquals("assistant", stopped!!.role)
            assertEquals(partialText, stopped.content)
            assertEquals("stopped:assistant:$promptId:0", stopped.id)

            val loaded = context.load()
            assertEquals(0, loaded.eventCount)
            val repaired = loaded.messages.firstOrNull { it.role == "tool" && it.toolCallId == "orphan_call" }
            assertNotNull("cancellation cleanup must repair persisted orphan tool calls", repaired)
            assertEquals(ContextRepair.CANCELLED_TOOL_RESULT, repaired!!.content)
            assertNotNull(contextDao.getCheckpoint())
            assertTrue(contextDao.getCheckpoint()!!.messagesJson.contains("orphan_call"))

            // Simulate process restart: recovery must not requeue the cancelled prompt.
            val recoveryKimi = RecoveryProbeKimiGateway()
            val restarted = DirectorEngine(
                scope = recoveryScope,
                chat = chat,
                contextStore = context,
                settings = settings,
                tools = tools,
                kimi = recoveryKimi,
                clock = { 100L },
            )
            restarted.startRecovery()
            withTimeout(5_000) {
                activePromptQueried.await()
                triggersQueried.await()
            }
            val recovered = withTimeoutOrNull(300) {
                recoveryKimi.started.await()
                true
            }
            assertTrue(
                "Stopped prompt must not be requeued after restart (requests=${recoveryKimi.requestCount.get()})",
                recovered == null,
            )
            assertEquals(0, recoveryKimi.requestCount.get())
            assertFalse(restarted.state.value.running)
            assertFalse(restarted.state.value.active)
            assertEquals(ChatStore.PROMPT_CANCELLED, pendingDao.getById(promptId)?.status)
        } finally {
            recoveryScope.cancel()
            scope.cancel()
        }
    }

    @Test
    fun directorWithoutApiKeyReportsMissingKeyAndDoesNotCallKimi() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            val timelineDao = FakeTimelineDao()
            val pendingDao = FakePendingPromptDao()
            val chat = ChatStore(timelineDao, pendingDao, FakeTriggerDao(), InlineTestRunner) { 1L }
            val context = ContextStore(EngineFakeContextDao(), InlineTestRunner) { 1L }
            val settings = SettingsStore(
                FakeSettingsDao(),
                SecretBox(JvmAesGcmCipher(KeyGenerator.getInstance("AES").apply { init(256) }.generateKey())),
            )
            val kimi = ScriptedKimiGateway(emptyList())
            val documents = DocumentStore(FakeDocumentDao(), InlineTestRunner) { 1L }
            val tools = DirectorTools(
                todos = TodoStore(FakeTodoDao()) { 1L },
                documents = documents,
                settings = settings,
                cache = FakeNodeDataStore(paired = null),
                gateway = FakeNodeGateway(),
                kimi = kimi,
                chat = chat,
                clock = { 1L },
            )
            val engine = DirectorEngine(
                scope = scope,
                chat = chat,
                contextStore = context,
                settings = settings,
                tools = tools,
                kimi = kimi,
                clock = { 1L },
            )
            val promptId = ChatStore.newPromptId()
            chat.appendUserPrompt(promptId, "Hello")
            engine.enqueuePrompt(promptId)
            withTimeout(5_000) {
                while (pendingDao.getById(promptId)?.status != ChatStore.PROMPT_DONE ||
                    engine.state.value.running
                ) {
                    delay(10)
                }
            }
            assertTrue(kimi.requests.isEmpty())
            val errorMessage = chat.getMessage("error:$promptId")
            assertNotNull(errorMessage)
            assertEquals(ChatStore.STATUS_ERROR_NO_KEY, errorMessage!!.status)
            assertTrue(context.load().messages.isEmpty())
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun effectiveDirectorSystemPromptCarriesExplorationPolicy() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            val timelineDao = FakeTimelineDao()
            val pendingDao = FakePendingPromptDao()
            val chat = ChatStore(timelineDao, pendingDao, FakeTriggerDao(), InlineTestRunner) { 7L }
            val context = ContextStore(EngineFakeContextDao(), InlineTestRunner) { 7L }
            val settingsDao = FakeSettingsDao()
            val settings = SettingsStore(
                settingsDao,
                SecretBox(JvmAesGcmCipher(KeyGenerator.getInstance("AES").apply { init(256) }.generateKey())),
            )
            settings.saveApiKey("director-test-key")
            // A stale custom prompt row from an older build must never replace the built-in prompt.
            settingsDao.put(SettingEntity(SettingsStore.KEY_AGENT_PROMPT, "STALE CUSTOM DIRECTOR PROMPT"))
            // Saving the Agent settings screen with an untouched prompt (effort and threshold only)
            // must not freeze a copy of the built-in prompt in storage.
            settings.saveAgentSettings(
                AgentSettings(
                    effort = "high",
                    contextThresholdPercent = 80,
                ),
            )
            assertEquals(
                "STALE CUSTOM DIRECTOR PROMPT",
                settingsDao.get(SettingsStore.KEY_AGENT_PROMPT),
            )
            val kimi = ScriptedKimiGateway(
                listOf(
                    KimiCompletion(
                        content = "I will delegate the exploration.",
                        reasoning = null,
                        toolCalls = emptyList(),
                        usage = TokenUsage(promptTokens = 50, completionTokens = 5, totalTokens = 55),
                        finishReason = "stop",
                    ),
                ),
            )
            val documents = DocumentStore(FakeDocumentDao(), InlineTestRunner) { 7L }
            val tools = DirectorTools(
                todos = TodoStore(FakeTodoDao()) { 7L },
                documents = documents,
                settings = settings,
                cache = FakeNodeDataStore(paired = null),
                gateway = FakeNodeGateway(),
                kimi = kimi,
                chat = chat,
                clock = { 7L },
            )
            val engine = DirectorEngine(
                scope = scope,
                chat = chat,
                contextStore = context,
                settings = settings,
                tools = tools,
                kimi = kimi,
                clock = { 7L },
            )
            val promptId = ChatStore.newPromptId()
            chat.appendUserPrompt(promptId, "Explore the module layout")
            engine.enqueuePrompt(promptId)
            withTimeout(5_000) {
                while (pendingDao.getById(promptId)?.status != ChatStore.PROMPT_DONE ||
                    engine.state.value.running
                ) {
                    delay(10)
                }
            }
            val systemMessage = kimi.requests.first().second.first().jsonObject
            assertEquals("system", systemMessage["role"]!!.jsonPrimitive.content)
            val systemContent = systemMessage["content"]!!.jsonPrimitive.content
            assertTrue(systemContent.startsWith(DEFAULT_AGENT_PROMPT))
            assertTrue(systemContent.contains("delegate_task"))
            assertTrue(systemContent.contains("trivial bounded lookups"))
            assertFalse(systemContent.contains("STALE CUSTOM DIRECTOR PROMPT"))
            assertEquals("high", kimi.efforts.first())
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun complexPromptContinuesPastSixteenToolRoundsAndFinishesOnce() = runBlocking {
        val fixture = DirectorEngineFixture()
        try {
            fixture.settings.saveApiKey("director-test-key")
            val toolRounds = 18
            val kimi = ScriptedKimiGateway(
                (0 until toolRounds).map { toolRoundCompletion(it) } +
                    KimiCompletion(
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
                (0 until toolRounds).map { toolRoundCompletion(it) } +
                    KimiCompletion(
                        content = "Worker output reviewed and reported.",
                        reasoning = null,
                        toolCalls = emptyList(),
                        usage = TokenUsage(promptTokens = 700, completionTokens = 15, totalTokens = 715),
                        finishReason = "stop",
                    ),
            )
            val tools = fixture.tools(kimi)
            val engine = fixture.engine(kimi, tools)
            val worker = WorkerSnapshot(
                id = "w-long",
                projectId = "p1",
                profileId = "prof-1",
                name = "Builder",
                status = "idle",
                turn = 2,
                result = "Refactor complete",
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
            val kimi = ScriptedKimiGateway((0 until 20).map { toolRoundCompletion(it) })
            val tools = fixture.tools(kimi)
            val engine = fixture.engineWithBudget(
                kimi = kimi,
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
            val worker = WorkerSnapshot(
                id = "w-guard",
                projectId = "p1",
                profileId = "prof-1",
                name = "Builder",
                status = "idle",
                turn = 0,
                result = "Finished",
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

private suspend fun awaitPromptDone(
    engine: DirectorEngine,
    fixture: DirectorEngineFixture,
    promptId: String,
) {
    withTimeout(30_000) {
        while (
            fixture.pendingDao.getById(promptId)?.status != ChatStore.PROMPT_DONE ||
            engine.state.value.running ||
            engine.state.value.pendingTriggers > 0
        ) {
            delay(10)
        }
    }
}

/** One scripted read-only tool round that advances the Director to the next model call. */
private fun toolRoundCompletion(round: Int): KimiCompletion = KimiCompletion(
    content = null,
    reasoning = "Round $round: reviewing the document index.",
    toolCalls = listOf(
        KimiToolCall(
            id = "call_$round",
            name = "document_list",
            arguments = "{}",
        ),
    ),
    usage = TokenUsage(
        promptTokens = 100 + round,
        completionTokens = 10,
        totalTokens = 110 + round,
    ),
    finishReason = "tool_calls",
)

/**
 * Shared stores for DirectorEngine round-budget tests. [engine] and [engineIn] keep the production
 * round parameters so the tests exercise the shipped defaults.
 */
private class DirectorEngineFixture {
    val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    val pendingDao = FakePendingPromptDao()
    val triggerDao = FakeTriggerDao()
    val contextDao = EngineFakeContextDao()
    val chat = ChatStore(FakeTimelineDao(), pendingDao, triggerDao, InlineTestRunner) { 100L }
    val context = ContextStore(contextDao, InlineTestRunner) { 100L }
    val settings = SettingsStore(
        FakeSettingsDao(),
        SecretBox(JvmAesGcmCipher(KeyGenerator.getInstance("AES").apply { init(256) }.generateKey())),
    )

    fun tools(kimi: KimiGateway): DirectorTools = DirectorTools(
        todos = TodoStore(FakeTodoDao()) { 100L },
        documents = DocumentStore(FakeDocumentDao(), InlineTestRunner) { 100L },
        settings = settings,
        cache = FakeNodeDataStore(paired = null),
        gateway = FakeNodeGateway(),
        kimi = kimi,
        chat = chat,
        clock = { 100L },
    )

    fun engine(kimi: KimiGateway, tools: DirectorTools): DirectorEngine =
        engineIn(scope, kimi, tools)

    fun engineIn(scope: CoroutineScope, kimi: KimiGateway, tools: DirectorTools): DirectorEngine =
        DirectorEngine(
            scope = scope,
            chat = chat,
            contextStore = context,
            settings = settings,
            tools = tools,
            kimi = kimi,
            clock = { 100L },
        )

    fun engineWithBudget(
        kimi: KimiGateway,
        tools: DirectorTools,
        maxRounds: Int,
        maxTotalRounds: Int,
    ): DirectorEngine = DirectorEngine(
        scope = scope,
        chat = chat,
        contextStore = context,
        settings = settings,
        tools = tools,
        kimi = kimi,
        clock = { 100L },
        maxRounds = maxRounds,
        maxTotalRounds = maxTotalRounds,
    )

    fun close() {
        scope.cancel()
    }
}

class ScriptedKimiGateway(
    private val script: List<KimiCompletion>,
) : KimiGateway {
    val requests: MutableList<Triple<String, JsonArray, List<ToolSpec>>> = mutableListOf()
    private var call = 0

    override suspend fun streamChat(
        apiKey: String,
        messages: JsonArray,
        tools: List<ToolSpec>,
        reasoningEffort: String,
        onDelta: (KimiDelta) -> Unit,
    ): KimiCompletion {
        requests += Triple(apiKey, messages, tools)
        efforts += reasoningEffort
        val completion = script.getOrNull(call) ?: error("No scripted Kimi completion")
        call++
        if (completion.reasoning != null) onDelta(KimiDelta(reasoning = completion.reasoning))
        if (completion.content != null) onDelta(KimiDelta(content = completion.content))
        if (completion.toolCalls.isNotEmpty()) onDelta(KimiDelta(toolCallsChanged = true))
        return completion
    }

    val efforts: MutableList<String> = mutableListOf()

    override suspend fun webSearch(
        apiKey: String,
        query: String,
        count: Int,
        needContent: Boolean,
    ): String = """{"search_results":[]}"""

    override suspend fun fetch(apiKey: String, url: String): String = """{"content":""}"""

    override suspend fun testApiKey(apiKey: String) = Unit
}

private class EngineFakeContextDao : ContextDao {
    private var checkpoint: ContextCheckpointEntity? = null
    private val events = mutableListOf<ContextEventEntity>()
    private var nextSeq = 1L
    override suspend fun getCheckpoint(): ContextCheckpointEntity? = checkpoint
    override suspend fun putCheckpoint(checkpoint: ContextCheckpointEntity) {
        this.checkpoint = checkpoint
    }
    override suspend fun getEvents(): List<ContextEventEntity> = events.sortedBy { it.seq }
    override suspend fun insertEvent(event: ContextEventEntity): Long {
        if (event.localId != null && events.any { it.localId == event.localId }) return -1L
        val stored = event.copy(seq = nextSeq++)
        events += stored
        return stored.seq
    }
    override suspend fun deleteEventsUpTo(seq: Long) {
        events.removeAll { it.seq <= seq }
    }
    override suspend fun deleteAllEvents() {
        events.clear()
    }
}

private class CancellationEnforcingTimelineDao(private val delegate: TimelineDao) : TimelineDao {
    override fun observeAll() = delegate.observeAll()
    override suspend fun getById(id: String): TimelineMessageEntity? {
        currentCoroutineContext().ensureActive()
        return delegate.getById(id)
    }
    override suspend fun upsert(message: TimelineMessageEntity) {
        currentCoroutineContext().ensureActive()
        delegate.upsert(message)
    }
    override suspend fun deleteById(id: String) {
        currentCoroutineContext().ensureActive()
        delegate.deleteById(id)
    }
    override suspend fun deleteAll() {
        currentCoroutineContext().ensureActive()
        delegate.deleteAll()
    }
}

private class CancellationEnforcingPendingPromptDao(
    private val delegate: PendingPromptDao,
    private val onGetActive: () -> Unit = {},
) : PendingPromptDao {
    override suspend fun getAll(): List<PendingPromptEntity> {
        currentCoroutineContext().ensureActive()
        return delegate.getAll()
    }
    override suspend fun getById(id: String): PendingPromptEntity? {
        currentCoroutineContext().ensureActive()
        return delegate.getById(id)
    }
    override suspend fun getActive(): List<PendingPromptEntity> {
        currentCoroutineContext().ensureActive()
        return delegate.getActive().also { onGetActive() }
    }
    override suspend fun upsert(prompt: PendingPromptEntity) {
        currentCoroutineContext().ensureActive()
        delegate.upsert(prompt)
    }
    override suspend fun updateStatus(id: String, status: String) {
        currentCoroutineContext().ensureActive()
        delegate.updateStatus(id, status)
    }
    override suspend fun markRunningPending() {
        currentCoroutineContext().ensureActive()
        delegate.markRunningPending()
    }
}

private class CancellationEnforcingTriggerDao(
    private val delegate: DirectorTriggerDao,
    private val onListUnconsumed: () -> Unit = {},
) : DirectorTriggerDao {
    override suspend fun insertIgnore(trigger: DirectorTriggerEntity): Long {
        currentCoroutineContext().ensureActive()
        return delegate.insertIgnore(trigger)
    }
    override suspend fun get(key: String): DirectorTriggerEntity? {
        currentCoroutineContext().ensureActive()
        return delegate.get(key)
    }
    override suspend fun listUnconsumed(): List<DirectorTriggerEntity> {
        currentCoroutineContext().ensureActive()
        return delegate.listUnconsumed().also { onListUnconsumed() }
    }
    override suspend fun markConsumed(key: String, at: Long) {
        currentCoroutineContext().ensureActive()
        delegate.markConsumed(key, at)
    }
    override fun observeUnconsumedCount() = delegate.observeUnconsumedCount()
}

private class CancellationEnforcingContextDao(private val delegate: ContextDao) : ContextDao {
    override suspend fun getCheckpoint(): ContextCheckpointEntity? {
        currentCoroutineContext().ensureActive()
        return delegate.getCheckpoint()
    }
    override suspend fun putCheckpoint(checkpoint: ContextCheckpointEntity) {
        currentCoroutineContext().ensureActive()
        delegate.putCheckpoint(checkpoint)
    }
    override suspend fun getEvents(): List<ContextEventEntity> {
        currentCoroutineContext().ensureActive()
        return delegate.getEvents()
    }
    override suspend fun insertEvent(event: ContextEventEntity): Long {
        currentCoroutineContext().ensureActive()
        return delegate.insertEvent(event)
    }
    override suspend fun deleteEventsUpTo(seq: Long) {
        currentCoroutineContext().ensureActive()
        delegate.deleteEventsUpTo(seq)
    }
    override suspend fun deleteAllEvents() {
        currentCoroutineContext().ensureActive()
        delegate.deleteAllEvents()
    }
}

private class SuspendingStreamKimiGateway(
    private val partial: String,
    private val started: CompletableDeferred<Unit>,
) : KimiGateway {
    val requestCount = AtomicInteger(0)

    override suspend fun streamChat(
        apiKey: String,
        messages: JsonArray,
        tools: List<ToolSpec>,
        reasoningEffort: String,
        onDelta: (KimiDelta) -> Unit,
    ): KimiCompletion {
        requestCount.incrementAndGet()
        onDelta(KimiDelta(content = partial))
        started.complete(Unit)
        awaitCancellation()
    }

    override suspend fun webSearch(apiKey: String, query: String, count: Int, needContent: Boolean): String =
        """{"search_results":[]}"""

    override suspend fun fetch(apiKey: String, url: String): String = """{"content":""}"""

    override suspend fun testApiKey(apiKey: String) = Unit
}

private class RecoveryProbeKimiGateway : KimiGateway {
    val requestCount = AtomicInteger(0)
    val started = CompletableDeferred<Unit>()

    override suspend fun streamChat(
        apiKey: String,
        messages: JsonArray,
        tools: List<ToolSpec>,
        reasoningEffort: String,
        onDelta: (KimiDelta) -> Unit,
    ): KimiCompletion {
        requestCount.incrementAndGet()
        started.complete(Unit)
        return KimiCompletion(
            content = "unexpected recovery run",
            reasoning = null,
            toolCalls = emptyList(),
            usage = null,
            finishReason = "stop",
        )
    }

    override suspend fun webSearch(apiKey: String, query: String, count: Int, needContent: Boolean): String =
        """{"search_results":[]}"""

    override suspend fun fetch(apiKey: String, url: String): String = """{"content":""}"""

    override suspend fun testApiKey(apiKey: String) = Unit
}
