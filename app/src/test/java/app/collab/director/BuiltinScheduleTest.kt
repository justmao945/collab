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
import app.collab.data.MemoryStore
import app.collab.data.ScheduleStore
import app.collab.data.SettingsStore
import app.collab.data.TodoStore
import app.collab.data.WorkerSummaryStore
import app.collab.model.ModelCompletion
import app.collab.model.ModelToolCall
import app.collab.net.NodeJson
import app.collab.provider.ProviderCatalog
import app.collab.schedule.MEMORY_CONSOLIDATION_SYSTEM_PROMPT
import app.collab.schedule.MemoryConsolidationAgent
import app.collab.schedule.ScheduleEntry
import app.collab.schedule.ScheduleEvaluator
import app.collab.schedule.ScheduledTaskAgent
import app.collab.schedule.ScheduledTaskRunnerImpl
import app.collab.storage.JvmAesGcmCipher
import app.collab.storage.SecretBox
import java.time.ZoneId
import java.time.ZonedDateTime
import javax.crypto.KeyGenerator
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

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
        assertEquals(ScheduleStore.BUILTIN_CONSOLIDATE_PROMPT, first.prompt)
        assertFalse(first.prompt.contains("\"action\":\"consolidate\""))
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
    fun legacyBuiltinPromptIsRepairedWhilePreservingEnabledAndLocalTime() = runBlocking {
        val dao = FakeSettingsDao()
        val settings = settings(dao)
        val legacy = ScheduleEntry(
            id = ScheduleStore.BUILTIN_CONSOLIDATE_ID,
            name = ScheduleStore.BUILTIN_CONSOLIDATE_NAME,
            prompt = "Run the scheduled memory consolidation. Call the memory tool with {\"action\":\"consolidate\"}",
            kind = ScheduleEntry.KIND_DAILY,
            localTime = "04:45",
            enabled = false,
            builtin = true,
            lastStatus = ScheduleEntry.STATUS_SUCCESS,
            lastReport = "old report",
            createdAt = 5_000L,
        )
        settings.putSetting(
            ScheduleStore.KEY_SCHEDULES,
            NodeJson.encodeToString(ListSerializer(ScheduleEntry.serializer()), listOf(legacy)),
        )
        val store = ScheduleStore(settings) { 20_000L }
        val repaired = store.snapshot().single()
        assertEquals(ScheduleStore.BUILTIN_CONSOLIDATE_PROMPT, repaired.prompt)
        assertFalse("enabled flag preserved", repaired.enabled)
        assertEquals("04:45", repaired.localTime)
        assertEquals(ScheduleEntry.STATUS_SUCCESS, repaired.lastStatus)
        assertEquals("old report", repaired.lastReport)
        assertNull(repaired.nextRunAt)
        val enabled = store.setEnabled(repaired.id, true)!!
        assertTrue(enabled.enabled)
        assertEquals(ScheduleEvaluator.nextRun(enabled, 20_000L), enabled.nextRunAt)
        assertTrue(enabled.nextRunAt != null)
    }

    @Test
    fun memoryConsolidateActionReturnsRealCountsFromAgent() = runBlocking {
        val settings = settings(FakeSettingsDao())
        settings.saveApiKey("test-key")
        val memory = MemoryStore(FakeMemoryDao(), settings, { 100_000L })
        memory.write("keep", "keep this", null)
        memory.write("old", "old value", null)
        memory.write("target", "target value", null)
        memory.write("gone", "gone value", null)
        val gateway = ScriptedAgentGateway(
            listOf(
                ModelCompletion(
                    content = null,
                    reasoning = "Merging duplicates.",
                    toolCalls = listOf(
                        ModelToolCall(
                            id = "m1",
                            name = "memory",
                            arguments = """{"action":"merge","scope":"global","keys":["old","target"],"into":"target","value":"merged value","kind":"fact","importance":4}""",
                        ),
                        ModelToolCall(
                            id = "m2",
                            name = "memory",
                            arguments = """{"action":"forget","scope":"global","keys":["gone"]}""",
                        ),
                        ModelToolCall(
                            id = "m3",
                            name = "memory",
                            arguments = """{"action":"write","scope":"global","key":"keep","value":"keep this","kind":"fact","importance":5}""",
                        ),
                    ),
                    usage = null,
                    finishReason = "tool_calls",
                ),
                ModelCompletion(
                    content = "已整理完毕。",
                    reasoning = null,
                    toolCalls = emptyList(),
                    usage = null,
                    finishReason = "stop",
                ),
            ),
        )
        val tools = tools(settings, ScheduleStore(settings) { 100_000L }, memory, gateway)
        val response = parse(
            tools.execute(ModelToolCall("c1", "memory", """{"action":"consolidate"}"""), "assistant:1"),
        )
        assertEquals("true", response["ok"]!!.jsonPrimitive.content)
        assertEquals("1", response["merges"]!!.jsonPrimitive.content)
        assertEquals("1", response["removedKeys"]!!.jsonPrimitive.content)
        assertEquals("1", response["written"]!!.jsonPrimitive.content)
        assertEquals("1", response["forgotten"]!!.jsonPrimitive.content)
        assertEquals("3", response["toolCalls"]!!.jsonPrimitive.content)
        val report = response["report"]!!.jsonPrimitive.content
        assertTrue(report.contains("合并 1 组（减少 1 条）"))
        assertTrue(report.contains("更新/归一 1 条"))
        assertTrue(report.contains("清理 1 条"))
        assertFalse(report.contains("999"))
        val after = memory.snapshot()
        assertEquals("merged value", after.global.first { it.key == "target" }.value)
        assertEquals(5, after.global.first { it.key == "keep" }.importance)
        assertFalse(after.global.any { it.key == "old" || it.key == "gone" })
        assertTrue(gateway.requests.first().messages.firstContent("system").contains(MEMORY_CONSOLIDATION_SYSTEM_PROMPT))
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
    fun builtinScheduleRunsConsolidationAgentThroughRunner() = runBlocking {
        val zone = ZoneId.systemDefault()
        val createdAt = ZonedDateTime.of(2026, 5, 1, 2, 0, 0, 0, zone).toInstant().toEpochMilli()
        val dueAt = ZonedDateTime.of(2026, 5, 1, 4, 0, 0, 0, zone).toInstant().toEpochMilli()
        val fixture = RunnerFixture(createdAt)
        fixture.settings.saveApiKey("test-key")
        fixture.memory.write("stale", "old fact", null)
        fixture.settings.saveApiKey("oc-key", ProviderCatalog.OPENCODE_GO)
        fixture.gateway.replies = ArrayDeque(
            listOf(
                ModelCompletion(
                    content = null,
                    reasoning = "Pruning stale memory.",
                    toolCalls = listOf(
                        ModelToolCall(
                            id = "f1",
                            name = "memory",
                            arguments = """{"action":"forget","scope":"global","keys":["stale"]}""",
                        ),
                    ),
                    usage = null,
                    finishReason = "tool_calls",
                ),
                ModelCompletion(
                    content = "已清理过期条目。",
                    reasoning = null,
                    toolCalls = emptyList(),
                    usage = null,
                    finishReason = "stop",
                ),
            ),
        )
        val scheduled = fixture.schedules.get(ScheduleStore.BUILTIN_CONSOLIDATE_ID)!!
        assertTrue(fixture.schedules.due(dueAt, zone).any { it.id == scheduled.id })
        fixture.now = dueAt
        assertEquals(1, fixture.runner.runDueSchedules(dueAt))

        val updated = fixture.schedules.get(scheduled.id)!!
        assertEquals(ScheduleStore.BUILTIN_CONSOLIDATE_PROMPT, updated.prompt)
        assertEquals(ScheduleEntry.STATUS_SUCCESS, updated.lastStatus)
        assertEquals(dueAt, updated.lastRunAt)
        assertTrue(updated.lastReport.orEmpty().contains("清理 1 条"))
        assertTrue(fixture.memory.snapshot().global.isEmpty())
        assertTrue(fixture.chat.timeline().isEmpty())

        val request = fixture.gateway.requests.first()
        assertEquals("opencode-go", request.providerId)
        assertEquals("deepseek-v4.1-flash", request.modelId)
        assertEquals("low", request.reasoningEffort)
        assertEquals(listOf("memory"), request.toolNames)
        val system = request.messages.firstContent("system")
        assertTrue(system.contains(MEMORY_CONSOLIDATION_SYSTEM_PROMPT))
    }

    @Test
    fun builtinScheduleSkipsModelWhenMemoryIsEmpty() = runBlocking {
        val zone = ZoneId.systemDefault()
        val createdAt = ZonedDateTime.of(2026, 5, 1, 2, 0, 0, 0, zone).toInstant().toEpochMilli()
        val dueAt = ZonedDateTime.of(2026, 5, 1, 4, 0, 0, 0, zone).toInstant().toEpochMilli()
        val fixture = RunnerFixture(createdAt)
        fixture.schedules.ensureBuiltin()
        fixture.now = dueAt
        assertEquals(1, fixture.runner.runDueSchedules(dueAt))
        val updated = fixture.schedules.get(ScheduleStore.BUILTIN_CONSOLIDATE_ID)!!
        assertEquals(ScheduleEntry.STATUS_SUCCESS, updated.lastStatus)
        assertEquals("暂无记忆需要整理", updated.lastReport)
        assertTrue(fixture.gateway.requests.isEmpty())
        assertTrue(fixture.chat.timeline().isEmpty())
    }

    private class RunnerFixture(createdAt: Long) {
        var now = createdAt
        val settings = SettingsStore(
            FakeSettingsDao(),
            SecretBox(JvmAesGcmCipher(KeyGenerator.getInstance("AES").apply { init(256) }.generateKey())),
        )
        val schedules = ScheduleStore(settings) { this.now }
        val memory = MemoryStore(FakeMemoryDao(), settings, { this.now })
        val chat = ChatStore(FakeTimelineDao(), FakePendingPromptDao(), FakeTriggerDao(), InlineTestRunner) { this.now }
        val gateway = ScriptedAgentGateway()
        val tools = DirectorTools(
            todos = TodoStore(FakeTodoDao()) { this.now },
            settings = settings,
            memory = memory,
            cache = FakeNodeDataStore(paired = null),
            workers = WorkerSummaryStore(),
            gateway = FakeNodeGateway(),
            directorGateway = gateway,
            chat = chat,
            clock = { this.now },
            schedules = schedules,
        )
        val runner = ScheduledTaskRunnerImpl(
            schedules = schedules,
            agent = ScheduledTaskAgent(
                settings = settings,
                gateway = gateway,
                directorTools = tools,
                consolidationAgent = MemoryConsolidationAgent(
                    settings = settings,
                    memory = memory,
                    gateway = gateway,
                    clock = { this.now },
                ),
                clock = { this.now },
            ),
            clock = { this.now },
        )
    }

    private fun tools(
        settings: SettingsStore,
        schedules: ScheduleStore,
        memory: MemoryStore,
        gateway: app.collab.net.DirectorGateway,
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

    private fun JsonArray.firstContent(role: String): String =
        map { it.jsonObject }
            .first { it["role"]?.jsonPrimitive?.content == role }["content"]!!
            .jsonPrimitive.content

    private fun parse(raw: String): JsonObject = NodeJson.parseToJsonElement(raw) as JsonObject
}
