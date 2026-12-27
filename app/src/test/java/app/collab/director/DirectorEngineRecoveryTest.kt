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


class DirectorEngineRecoveryTest {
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
                settings = settings,
                cache = FakeNodeDataStore(paired = null),
                workers = WorkerSummaryStore(),
                gateway = FakeNodeGateway(),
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
                            ModelToolCall(
                                id = "orphan_call",
                                name = "todo",
                                arguments = """{"action":"list"}""",
                            ),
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
                gateway = recoveryKimi,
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
            val tools = DirectorTools(
                todos = TodoStore(FakeTodoDao()) { 1L },
                settings = settings,
                cache = FakeNodeDataStore(paired = null),
                workers = WorkerSummaryStore(),
                gateway = FakeNodeGateway(),
                directorGateway = kimi,
                chat = chat,
                clock = { 1L },
            )
            val engine = DirectorEngine(
                scope = scope,
                chat = chat,
                contextStore = context,
                settings = settings,
                tools = tools,
                gateway = kimi,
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
                    ModelCompletion(
                        content = "I will delegate the exploration.",
                        reasoning = null,
                        toolCalls = emptyList(),
                        usage = TokenUsage(promptTokens = 50, completionTokens = 5, totalTokens = 55),
                        finishReason = "stop",
                    ),
                ),
            )
            val tools = DirectorTools(
                todos = TodoStore(FakeTodoDao()) { 7L },
                settings = settings,
                cache = FakeNodeDataStore(paired = null),
                workers = WorkerSummaryStore(),
                gateway = FakeNodeGateway(),
                directorGateway = kimi,
                chat = chat,
                clock = { 7L },
            )
            val engine = DirectorEngine(
                scope = scope,
                chat = chat,
                contextStore = context,
                settings = settings,
                tools = tools,
                gateway = kimi,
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
            assertTrue(systemContent.contains("<available_tools total=\"11\">"))
            assertTrue(systemContent.contains("- agent_list: "))
            assertTrue(systemContent.contains("- task: "))
            assertTrue(systemContent.contains("- task_wait: "))
            assertTrue(systemContent.contains("trivial bounded lookups"))
            assertFalse(systemContent.contains("delegate_task"))
            assertFalse(systemContent.contains("worker_profile_list"))
            assertFalse(systemContent.contains("STALE CUSTOM DIRECTOR PROMPT"))
            assertEquals("high", kimi.efforts.first())
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun reasoningOnlyFinalRecoversWithoutDuplicateProviderRoundOrBlankReply() = runBlocking {
        val fixture = DirectorEngineFixture()
        try {
            fixture.settings.saveApiKey("director-test-key")
            val promptId = ChatStore.newPromptId()
            fixture.chat.appendUserPrompt(promptId, "Think through the answer")
            fixture.chat.markPromptRunning(promptId)
            fixture.context.saveCheckpoint(
                messages = listOf(
                    ModelMessage(
                        localId = "prompt:$promptId",
                        role = "user",
                        content = "Think through the answer",
                        createdAt = 1,
                    ),
                    ModelMessage(
                        localId = "assistant:$promptId:0",
                        role = "assistant",
                        content = null,
                        reasoningContent = "Completed reasoning-only final",
                        toolCalls = emptyList(),
                        createdAt = 2,
                    ),
                ),
                digest = null,
                lastPromptTokens = 42,
            )
            val kimi = RecoveryProbeKimiGateway()
            val engine = fixture.engine(kimi, fixture.tools(kimi))
            engine.startRecovery()
            withTimeout(5_000) {
                while (
                    fixture.pendingDao.getById(promptId)?.status != ChatStore.PROMPT_DONE ||
                    engine.state.value.running
                ) {
                    delay(10)
                }
            }

            assertEquals(
                "crash after checkpointing a reasoning-only final must not replay the provider round",
                0,
                kimi.requestCount.get(),
            )
            assertFalse(engine.state.value.active)
            val timeline = fixture.chat.timeline()
            assertTrue(
                "reasoning-only recovery must not create a blank or mixed visible reply",
                timeline.none { it.role == "assistant" },
            )
            val loaded = fixture.context.load()
            assertEquals(
                listOf("prompt:$promptId", "assistant:$promptId:0"),
                loaded.messages.map { it.localId },
            )
        } finally {
            fixture.close()
        }
    }

    @Test
    fun whitespaceOnlyCompletionTakesEmptyCompletionErrorPathWithoutReplay() = runBlocking {
        val fixture = DirectorEngineFixture()
        try {
            fixture.settings.saveApiKey("director-test-key")
            val promptId = ChatStore.newPromptId()
            fixture.chat.appendUserPrompt(promptId, "Answer the question")
            val kimi = ScriptedKimiGateway(
                listOf(
                    ModelCompletion(
                        content = "  \n\t ",
                        reasoning = " \t\n ",
                        toolCalls = emptyList(),
                        usage = TokenUsage(promptTokens = 12, completionTokens = 0, totalTokens = 12),
                        finishReason = "stop",
                    ),
                ),
            )
            val engine = fixture.engine(kimi, fixture.tools(kimi))
            engine.enqueuePrompt(promptId)
            awaitPromptDone(engine, fixture, promptId)

            assertEquals(1, kimi.requests.size)
            assertEquals(ChatStore.PROMPT_DONE, fixture.pendingDao.getById(promptId)?.status)
            val error = fixture.chat.getMessage("error:$promptId")
            assertNotNull("whitespace-only completion must surface the empty-completion error", error)
            assertEquals(ChatStore.STATUS_ERROR, error!!.status)
            assertTrue(error.content.contains("empty completion"))
            assertTrue(
                fixture.chat.timeline().none {
                    it.role == "assistant" && it.status == ChatStore.STATUS_COMPLETE
                },
            )
            val loaded = fixture.context.load()
            assertTrue("no whitespace assistant message may be persisted", loaded.messages.none { it.role == "assistant" })

            val recovery = RecoveryProbeKimiGateway()
            val restarted = fixture.engine(recovery, fixture.tools(recovery))
            restarted.startRecovery()
            withTimeoutOrNull(300) { recovery.started.await() }
            assertEquals("restart must not replay a whitespace-only completion", 0, recovery.requestCount.get())
            assertEquals(ChatStore.PROMPT_DONE, fixture.pendingDao.getById(promptId)?.status)
        } finally {
            fixture.close()
        }
    }
}
