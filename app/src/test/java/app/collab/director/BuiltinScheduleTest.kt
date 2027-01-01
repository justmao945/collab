package app.collab.director

import app.collab.FakeMemoryDao
import app.collab.FakeNodeDataStore
import app.collab.FakeNodeGateway
import app.collab.FakePendingPromptDao
import app.collab.FakeSettingsDao
import app.collab.FakeTimelineDao
import app.collab.FakeTodoDao
import app.collab.FakeTriggerDao
import app.collab.InlineTestRunner
import app.collab.data.ChatStore
import app.collab.data.ContextStore
import app.collab.data.MemoryStore
import app.collab.data.ScheduleStore
import app.collab.data.SettingsStore
import app.collab.data.TodoStore
import app.collab.data.WorkerSummaryStore
import app.collab.model.ModelCompletion
import app.collab.model.ModelDelta
import app.collab.model.ModelToolCall
import app.collab.model.ToolSpec
import app.collab.net.DirectorGateway
import app.collab.net.NodeJson
import app.collab.schedule.DirectorScheduledTaskRunner
import app.collab.schedule.ScheduleEntry
import app.collab.storage.JvmAesGcmCipher
import app.collab.storage.SecretBox
import java.time.ZoneId
import java.time.ZonedDateTime
import javax.crypto.KeyGenerator
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

private class ConsolidationToolGateway(
    var consolidationReply: String = """{"keep":[],"merge":[],"drop":[],"update":[]}""",
) : DirectorGateway {
    var streamCalls = 0

    override suspend fun streamChat(
        providerId: String,
        modelId: String,
        apiKey: String,
        sessionId: String,
        messages: JsonArray,
        tools: List<ToolSpec>,
        reasoningEffort: String,
        onDelta: (ModelDelta) -> Unit,
    ): ModelCompletion {
        val system = ((messages.firstOrNull() as? JsonObject)?.get("content") as? JsonPrimitive)?.content.orEmpty()
        streamCalls++
        val content = when {
            system.contains(MEMORY_CONSOLIDATION_MARKER) -> consolidationReply
            system.contains(MEMORY_EXTRACTION_MARKER) -> """{"entries":[]}"""
            else -> "Done."
        }
        return ModelCompletion(
            content = content,
            reasoning = null,
            toolCalls = emptyList(),
            usage = null,
            finishReason = "stop",
        )
    }

    override suspend fun webSearch(
        providerId: String,
        apiKey: String,
        query: String,
        count: Int,
        needContent: Boolean,
    ): String = """{"search_results":[]}"""

    override suspend fun fetch(providerId: String, apiKey: String, url: String): String = """{"content":""}"""

    override suspend fun testApiKey(providerId: String, apiKey: String, sessionId: String) = Unit
}

class BuiltinScheduleTest {
    private fun settings(dao: FakeSettingsDao): SettingsStore = SettingsStore(
        dao,
        SecretBox(JvmAesGcmCipher(KeyGenerator.getInstance("AES").apply { init(256) }.generateKey())),
    )

    @Test
    fun builtinScheduleIsSeededIdempotentlyAndPreservesUserEdits() = runBlocking {
        val dao = FakeSettingsDao()
        val store = ScheduleStore(settings(dao)) { 10_000L }
        val first = store.ensureBuiltin()
        assertEquals(ScheduleStore.BUILTIN_CONSOLIDATE_ID, first.id)
        assertEquals(ScheduleStore.BUILTIN_CONSOLIDATE_NAME, first.name)
        assertEquals(ScheduleEntry.KIND_DAILY, first.kind)
        assertEquals("03:30", first.localTime)
        assertTrue(first.enabled)
        assertTrue(first.builtin)
        assertTrue(first.prompt.contains("\"action\":\"consolidate\""))
        val second = store.ensureBuiltin()
        assertEquals(first.id, second.id)
        assertEquals(1, store.snapshot().size)

        val edited = store.update(first.id) { it.copy(enabled = false, localTime = "04:45") }!!
        assertFalse(edited.enabled)
        assertEquals("04:45", edited.localTime)
        val reloaded = ScheduleStore(settings(dao)) { 20_000L }
        val persisted = reloaded.snapshot().single()
        assertEquals(first.id, persisted.id)
        assertFalse("user edit survives reload", persisted.enabled)
        assertEquals("04:45", persisted.localTime)
        val ensured = reloaded.ensureBuiltin()
        assertFalse("user edit survives re-seeding", ensured.enabled)
        assertEquals("04:45", ensured.localTime)
        assertEquals(ScheduleStore.BUILTIN_CONSOLIDATE_PROMPT, ensured.prompt)
        assertFalse("store refuses to delete the built-in", store.cancel(first.id))
        assertTrue(store.get(first.id) != null)
    }

    @Test
    fun memoryConsolidateActionAppliesPlanAndRejectsMalformed() = runBlocking {
        val settings = settings(FakeSettingsDao())
        settings.saveApiKey("test-key")
        val memory = MemoryStore(FakeMemoryDao(), settings, { 100_000L })
        memory.write("keep", "keep this", null)
        memory.write("old", "old value", null)
        memory.write("target", "target value", null)
        memory.write("gone", "gone value", null)
        val gateway = ConsolidationToolGateway(
            """{"keep":["keep"],"merge":[{"into":"target","from":["old"],"value":"merged value"}],""" +
                """"drop":["gone"],"update":[{"key":"keep","importance":5}]}""",
        )
        val tools = tools(settings, ScheduleStore(settings) { 100_000L }, memory, gateway)
        val response = parse(
            tools.execute(ModelToolCall("c1", "memory", """{"action":"consolidate"}"""), "assistant:1"),
        )
        assertEquals("1", response["kept"]!!.jsonPrimitive.content)
        assertEquals("1", response["merged"]!!.jsonPrimitive.content)
        assertEquals("1", response["dropped"]!!.jsonPrimitive.content)
        assertEquals("1", response["updated"]!!.jsonPrimitive.content)
        val after = memory.snapshot()
        assertEquals("merged value", after.global.first { it.key == "target" }.value)
        assertEquals(5, after.global.first { it.key == "keep" }.importance)
        assertFalse(after.global.any { it.key == "old" || it.key == "gone" })

        gateway.consolidationReply = """{"drop":["missing"]}"""
        val failed = parse(
            tools.execute(ModelToolCall("c2", "memory", """{"action":"consolidate"}"""), "assistant:1"),
        )
        assertEquals("consolidation_failed", failed["error"]!!.jsonObject["code"]!!.jsonPrimitive.content)
        assertEquals("malformed plan changes nothing", after, memory.snapshot())
    }

    @Test
    fun builtinScheduleToolsAllowToggleAndTimeButRejectPromptAndCancel() = runBlocking {
        val settings = settings(FakeSettingsDao())
        val schedules = ScheduleStore(settings) { 10_000L }
        val tools = tools(settings, schedules, MemoryStore(FakeMemoryDao(), settings, { 10_000L }), FakeKimiGateway())
        val listed = parse(
            tools.execute(ModelToolCall("l1", "schedule", """{"action":"list"}"""), "assistant:1"),
        )
        val builtinJson = listed["schedules"]!!.jsonArray.map { it.jsonObject }.single { entry ->
            entry["id"]!!.jsonPrimitive.content == ScheduleStore.BUILTIN_CONSOLIDATE_ID
        }
        assertEquals("true", builtinJson["builtin"]!!.jsonPrimitive.content)

        val updated = parse(
            tools.execute(
                ModelToolCall(
                    "u1",
                    "schedule",
                    """{"action":"update","id":"${ScheduleStore.BUILTIN_CONSOLIDATE_ID}","enabled":false,"localTime":"05:15"}""",
                ),
                "assistant:1",
            ),
        )["schedule"]!!.jsonObject
        assertEquals("false", updated["enabled"]!!.jsonPrimitive.content)
        assertEquals("05:15", updated["localTime"]!!.jsonPrimitive.content)

        val promptEdit = parse(
            tools.execute(
                ModelToolCall(
                    "u2",
                    "schedule",
                    """{"action":"update","id":"${ScheduleStore.BUILTIN_CONSOLIDATE_ID}","prompt":"changed"}""",
                ),
                "assistant:1",
            ),
        )
        assertEquals("invalid_arguments", promptEdit["error"]!!.jsonObject["code"]!!.jsonPrimitive.content)
        assertEquals(
            ScheduleStore.BUILTIN_CONSOLIDATE_PROMPT,
            schedules.get(ScheduleStore.BUILTIN_CONSOLIDATE_ID)?.prompt,
        )

        val cancelled = parse(
            tools.execute(
                ModelToolCall(
                    "c1",
                    "schedule",
                    """{"action":"cancel","id":"${ScheduleStore.BUILTIN_CONSOLIDATE_ID}"}""",
                ),
                "assistant:1",
            ),
        )
        assertEquals("builtin_schedule", cancelled["error"]!!.jsonObject["code"]!!.jsonPrimitive.content)
        assertEquals(
            "builtin schedule cannot be deleted",
            cancelled["error"]!!.jsonObject["message"]!!.jsonPrimitive.content,
        )
        assertTrue(schedules.get(ScheduleStore.BUILTIN_CONSOLIDATE_ID) != null)
    }

    @Test
    fun builtinScheduleFiresConsolidationTriggerWithFixedPrompt() = runBlocking {
        val zone = ZoneId.systemDefault()
        val createdAt = ZonedDateTime.of(2026, 5, 1, 2, 0, 0, 0, zone).toInstant().toEpochMilli()
        val dueAt = ZonedDateTime.of(2026, 5, 1, 4, 0, 0, 0, zone).toInstant().toEpochMilli()
        val fixture = EngineFixture(createdAt)
        try {
            fixture.settings.saveApiKey("test-key")
            val scheduled = fixture.schedules.get(ScheduleStore.BUILTIN_CONSOLIDATE_ID)!!
            assertTrue(fixture.schedules.due(dueAt, zone).any { it.id == scheduled.id })
            fixture.kimi.script = listOf(finalCompletion("Consolidated memory."))
            val runner = DirectorScheduledTaskRunner(fixture.schedules, fixture.engine)
            assertEquals(1, runner.runDueSchedules(dueAt))
            withTimeout(5_000) {
                while (fixture.schedules.get(scheduled.id)?.lastStatus != ScheduleEntry.STATUS_SUCCESS) delay(10)
            }
            val row = fixture.chat.timeline().first { it.kind == ChatStore.KIND_SCHEDULE }
            assertTrue(row.content.contains(ScheduleStore.BUILTIN_CONSOLIDATE_PROMPT))
            assertTrue(row.content.contains(ScheduleStore.BUILTIN_CONSOLIDATE_NAME))
            val userMessage = fixture.kimi.requests.single().second
                .map { it.jsonObject }
                .first { it["role"]?.jsonPrimitive?.content == "user" }
            assertTrue(userMessage["content"]!!.jsonPrimitive.content.contains(ScheduleStore.BUILTIN_CONSOLIDATE_PROMPT))
        } finally {
            fixture.close()
        }
    }

    private class EngineFixture(createdAt: Long) {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val settings = SettingsStore(
            FakeSettingsDao(),
            SecretBox(JvmAesGcmCipher(KeyGenerator.getInstance("AES").apply { init(256) }.generateKey())),
        )
        val schedules = ScheduleStore(settings) { createdAt }
        val pendingDao = FakePendingPromptDao()
        val chat = ChatStore(FakeTimelineDao(), pendingDao, FakeTriggerDao(), InlineTestRunner) { createdAt }
        val context = ContextStore(EngineFakeContextDao(), InlineTestRunner) { createdAt }
        val kimi = MutableScriptKimiGateway()
        val tools = DirectorTools(
            todos = TodoStore(FakeTodoDao()) { createdAt },
            settings = settings,
            memory = MemoryStore(FakeMemoryDao(), settings, { createdAt }),
            cache = FakeNodeDataStore(paired = null),
            workers = WorkerSummaryStore(),
            gateway = FakeNodeGateway(),
            directorGateway = kimi,
            chat = chat,
            clock = { createdAt },
            schedules = schedules,
        )
        val engine = DirectorEngine(
            scope = scope,
            chat = chat,
            contextStore = context,
            settings = settings,
            tools = tools,
            gateway = kimi,
            clock = { createdAt },
            schedules = schedules,
        )

        fun close() {
            scope.cancel()
        }
    }

    private fun tools(
        settings: SettingsStore,
        schedules: ScheduleStore,
        memory: MemoryStore,
        gateway: DirectorGateway,
    ): DirectorTools = DirectorTools(
        todos = TodoStore(FakeTodoDao()) { 10_000L },
        settings = settings,
        memory = memory,
        cache = FakeNodeDataStore(paired = null),
        workers = WorkerSummaryStore(),
        gateway = FakeNodeGateway(),
        directorGateway = gateway,
        chat = ChatStore(FakeTimelineDao(), FakePendingPromptDao(), FakeTriggerDao(), InlineTestRunner) { 10_000L },
        clock = { 10_000L },
        schedules = schedules,
    )

    private fun finalCompletion(content: String) = ModelCompletion(
        content = content,
        reasoning = null,
        toolCalls = emptyList(),
        usage = null,
        finishReason = "stop",
    )

    private fun parse(raw: String): JsonObject = NodeJson.parseToJsonElement(raw) as JsonObject
}
