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
import app.collab.model.TokenUsage
import app.collab.net.NodeJson
import app.collab.provider.ProviderCatalog
import app.collab.schedule.MemoryConsolidationAgent
import app.collab.schedule.SCHEDULED_AGENT_SYSTEM_PROMPT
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

class ScheduleTest {
    private fun settings(dao: FakeSettingsDao): SettingsStore = SettingsStore(
        dao,
        SecretBox(JvmAesGcmCipher(KeyGenerator.getInstance("AES").apply { init(256) }.generateKey())),
    )

    @Test
    fun evaluatorHandlesIntervalAndDailyLocalTimesAcrossDays() {
        val created = 1_000_000L
        val every = 15
        val interval = ScheduleEntry(
            id = "s1",
            name = "Check",
            prompt = "Check status",
            kind = ScheduleEntry.KIND_INTERVAL,
            everyMinutes = every,
            createdAt = created,
        )
        assertFalse(ScheduleEvaluator.isDue(interval, created + every * 60_000L - 1))
        assertTrue(ScheduleEvaluator.isDue(interval, created + every * 60_000L))
        assertEquals(
            created + every * 60_000L,
            ScheduleEvaluator.nextRun(interval, created),
        )
        val ran = interval.copy(lastRunAt = created + every * 60_000L)
        assertFalse(ScheduleEvaluator.isDue(ran, created + every * 60_000L + 1))
        assertTrue(ScheduleEvaluator.isDue(ran, created + 2 * every * 60_000L))
        assertEquals(created + 2 * every * 60_000L, ScheduleEvaluator.nextRun(ran, created + every * 60_000L + 1))
        assertFalse(ScheduleEvaluator.isDue(interval.copy(enabled = false), created + 10 * every * 60_000L))
        assertNull(ScheduleEvaluator.nextRun(interval.copy(enabled = false), created))

        val zone = ZoneId.of("Asia/Shanghai")
        fun at(day: Int, hour: Int, minute: Int): Long =
            ZonedDateTime.of(2026, 1, day, hour, minute, 0, 0, zone).toInstant().toEpochMilli()
        val dailyCreated = at(1, 8, 0)
        val daily = ScheduleEntry(
            id = "d1",
            name = "Morning",
            prompt = "Summarize",
            kind = ScheduleEntry.KIND_DAILY,
            localTime = "09:30",
            createdAt = dailyCreated,
        )
        assertFalse(ScheduleEvaluator.isDue(daily, at(1, 9, 29), zone))
        assertTrue(ScheduleEvaluator.isDue(daily, at(1, 9, 30), zone))
        assertEquals(at(2, 9, 30), ScheduleEvaluator.nextRun(daily, at(1, 10, 0), zone))
        val dailyRan = daily.copy(lastRunAt = at(1, 9, 31))
        assertFalse(ScheduleEvaluator.isDue(dailyRan, at(1, 12, 0), zone))
        assertTrue(ScheduleEvaluator.isDue(dailyRan, at(2, 9, 30), zone))
        assertEquals(at(2, 9, 30), ScheduleEvaluator.nextRun(dailyRan, at(1, 12, 0), zone))
        // Created after today's occurrence waits until tomorrow.
        val late = daily.copy(createdAt = at(1, 10, 0))
        assertFalse(ScheduleEvaluator.isDue(late, at(1, 12, 0), zone))
        assertTrue(ScheduleEvaluator.isDue(late, at(2, 9, 30), zone))
        assertEquals(listOf("d1"), ScheduleEvaluator.due(listOf(interval, dailyRan), at(2, 9, 30), zone)
            .map { it.id }.filter { it == "d1" })
    }

    @Test
    fun scheduleStorePersistsAndTracksRuns() = runBlocking {
        val dao = FakeSettingsDao()
        var now = 5_000_000L
        val store = ScheduleStore(settings(dao)) { now }
        val added = store.add(
            ScheduleEntry(
                name = "Daily audit",
                prompt = "Audit the repo",
                kind = ScheduleEntry.KIND_INTERVAL,
                everyMinutes = 30,
                projectId = "p1",
            ),
        )
        assertTrue(added.id.isNotBlank())
        assertEquals(now + 30 * 60_000L, added.nextRunAt)
        val reloaded = ScheduleStore(settings(dao)) { now }
        assertEquals(added.id, reloaded.get(added.id)?.id)
        assertTrue(reloaded.snapshot().any { it.id == ScheduleStore.BUILTIN_CONSOLIDATE_ID && it.builtin })

        now += 30 * 60_000L
        assertTrue(reloaded.due(now).any { it.id == added.id })
        val finished = reloaded.markFinished(added.id, ScheduleEntry.STATUS_SUCCESS, "All good.", now)!!
        assertEquals(now, finished.lastRunAt)
        assertEquals(ScheduleEntry.STATUS_SUCCESS, finished.lastStatus)
        assertEquals("All good.", finished.lastReport)
        assertEquals(now + 30 * 60_000L, finished.nextRunAt)
        assertFalse(reloaded.due(now).any { it.id == added.id })

        now += 30 * 60_000L
        assertTrue(reloaded.due(now).any { it.id == added.id })
        val started = reloaded.markStarted(added.id, now)!!
        assertEquals(now, started.lastRunAt)
        assertEquals(ScheduleEntry.STATUS_RUNNING, started.lastStatus)
        assertEquals("prior report stays visible while running", "All good.", started.lastReport)
        assertEquals(now + 30 * 60_000L, started.nextRunAt)
        assertFalse(reloaded.due(now).any { it.id == added.id })
        val failed = reloaded.markFinished(
            added.id,
            ScheduleEntry.STATUS_ERROR,
            "x".repeat(5_000),
            now + 1_000L,
        )!!
        assertEquals(ScheduleEntry.STATUS_ERROR, failed.lastStatus)
        assertEquals(ScheduleEntry.MAX_REPORT_CHARS, failed.lastReport?.length)
        assertEquals(now + 1_000L + 30 * 60_000L, failed.nextRunAt)

        val disabled = reloaded.setEnabled(added.id, false)!!
        assertFalse(disabled.enabled)
        assertNull(disabled.nextRunAt)
        val finishedDisabled = reloaded.markFinished(
            added.id,
            ScheduleEntry.STATUS_SUCCESS,
            "ok",
            now + 2_000L,
        )!!
        assertNull(finishedDisabled.nextRunAt)
        assertTrue(reloaded.cancel(added.id))
        assertNull(reloaded.get(added.id))
        assertTrue(reloaded.snapshot().any { it.id == ScheduleStore.BUILTIN_CONSOLIDATE_ID })
    }

    @Test
    fun recoverInterruptedRunsConvertsStuckRunningToError() = runBlocking {
        var now = 10_000L
        val store = ScheduleStore(settings(FakeSettingsDao())) { now }
        val scheduled = store.add(
            ScheduleEntry(
                name = "Long task",
                prompt = "Run long task",
                kind = ScheduleEntry.KIND_INTERVAL,
                everyMinutes = 60,
            ),
        )
        val untouched = store.add(
            ScheduleEntry(
                name = "Queued task",
                prompt = "Run later",
                kind = ScheduleEntry.KIND_INTERVAL,
                everyMinutes = 60,
            ),
        )
        val dueAt = now + 60 * 60_000L
        assertEquals(ScheduleEntry.STATUS_RUNNING, store.markStarted(scheduled.id, dueAt)?.lastStatus)
        val beforeRecovery = store.get(scheduled.id)!!
        now = dueAt + 5_000L
        assertEquals(1, store.recoverInterruptedRuns(now))
        val recovered = store.get(scheduled.id)!!
        assertEquals(ScheduleEntry.STATUS_ERROR, recovered.lastStatus)
        assertEquals(ScheduleStore.INTERRUPTED_RUN_REPORT, recovered.lastReport)
        assertEquals("interrupted run keeps its start timestamp", beforeRecovery.lastRunAt, recovered.lastRunAt)
        assertEquals(
            ScheduleEvaluator.nextRun(recovered, now),
            recovered.nextRunAt,
        )
        assertNull(store.get(untouched.id)?.lastStatus)
        assertNull(store.get(untouched.id)?.lastReport)
        assertEquals(0, store.recoverInterruptedRuns(now))
    }

    @Test
    fun scheduleToolsActImmediatelyWithGetUpdateListCancel() = runBlocking {
        val dao = FakeSettingsDao()
        val settings = settings(dao)
        val schedules = ScheduleStore(settings) { 10_000L }
        val tools = tools(settings, schedules)
        val added = parse(
            tools.execute(
                ModelToolCall(
                    "s1",
                    "schedule",
                    """{"action":"add","name":"Morning","prompt":"Summarize the repo","kind":"daily","localTime":"09:30","tier":"small"}""",
                ),
                "assistant:prompt-1:0",
            ),
        )["schedule"]!!.jsonObject
        val id = added["id"]!!.jsonPrimitive.content
        assertEquals("daily", added["kind"]!!.jsonPrimitive.content)
        assertEquals("09:30", added["localTime"]!!.jsonPrimitive.content)
        assertEquals("small", added["tier"]!!.jsonPrimitive.content)
        assertTrue(added.containsKey("nextRunAt"))

        val fetched = parse(
            tools.execute(ModelToolCall("s-get", "schedule", """{"action":"get","id":"$id"}"""), "assistant:1"),
        )["schedule"]!!.jsonObject
        assertEquals("Morning", fetched["name"]!!.jsonPrimitive.content)
        assertEquals("daily", fetched["kind"]!!.jsonPrimitive.content)

        val updated = parse(
            tools.execute(
                ModelToolCall(
                    "s-upd",
                    "schedule",
                    """{"action":"update","id":"$id","name":"Updated","kind":"interval","everyMinutes":30,"enabled":false}""",
                ),
                "assistant:1",
            ),
        )["schedule"]!!.jsonObject
        assertEquals("Updated", updated["name"]!!.jsonPrimitive.content)
        assertEquals("interval", updated["kind"]!!.jsonPrimitive.content)
        assertEquals("30", updated["everyMinutes"]!!.jsonPrimitive.content)
        assertEquals("Summarize the repo", updated["prompt"]!!.jsonPrimitive.content)
        assertEquals("false", updated["enabled"]!!.jsonPrimitive.content)
        assertEquals(null, updated["localTime"])
        assertEquals(null, updated["nextRunAt"])

        val list = parse(
            tools.execute(ModelToolCall("s2", "schedule", """{"action":"list"}"""), "assistant:1"),
        )
        val listed = list["schedules"]!!.jsonArray.map { it.jsonObject }
        assertEquals(2, listed.size)
        assertEquals(
            "Updated",
            listed.first { it["id"]!!.jsonPrimitive.content == id }["name"]!!.jsonPrimitive.content,
        )
        val builtin = listed.first { it["id"]!!.jsonPrimitive.content == ScheduleStore.BUILTIN_CONSOLIDATE_ID }
        assertEquals("true", builtin["builtin"]!!.jsonPrimitive.content)
        assertEquals("daily", builtin["kind"]!!.jsonPrimitive.content)
        assertEquals("03:30", builtin["localTime"]!!.jsonPrimitive.content)

        val cancelled = parse(
            tools.execute(ModelToolCall("s3", "schedule", """{"action":"cancel","id":"$id"}"""), "assistant:1"),
        )
        assertTrue(cancelled["cancelled"]!!.jsonPrimitive.content.toBoolean())
        assertNull(schedules.get(id))
        assertTrue(schedules.get(ScheduleStore.BUILTIN_CONSOLIDATE_ID) != null)

        val bad = tools.execute(
            ModelToolCall(
                "s4",
                "schedule",
                """{"action":"add","name":"Bad","prompt":"x","kind":"interval","everyMinutes":5}""",
            ),
            "assistant:1",
        )
        assertEquals("invalid_arguments", parse(bad)["error"]!!.jsonObject["code"]!!.jsonPrimitive.content)
        val missing = parse(
            tools.execute(ModelToolCall("s5", "schedule", """{"action":"get","id":"missing"}"""), "assistant:1"),
        )
        assertEquals("not_found", missing["error"]!!.jsonObject["code"]!!.jsonPrimitive.content)
    }

    @Test
    fun runnerRunsDueScheduleToCompletionWithoutTouchingChatTimeline() = runBlocking {
        val fixture = RunnerFixture()
        fixture.settings.saveApiKey("oc-key", ProviderCatalog.OPENCODE_GO)
        val schedule = fixture.schedules.add(
            ScheduleEntry(
                name = "Nightly review",
                prompt = "Review open tasks",
                kind = ScheduleEntry.KIND_INTERVAL,
                everyMinutes = 60,
            ),
        )
        val dueAt = fixture.now + 60 * 60_000L
        fixture.now = dueAt
        fixture.gateway.replies = ArrayDeque(listOf(finalCompletion("Reviewed.")))
        assertEquals(1, fixture.runner.runDueSchedules(dueAt))

        val updated = fixture.schedules.get(schedule.id)!!
        assertEquals(dueAt, updated.lastRunAt)
        assertEquals(ScheduleEntry.STATUS_SUCCESS, updated.lastStatus)
        assertEquals("Reviewed.", updated.lastReport)
        assertEquals(dueAt + 60 * 60_000L, updated.nextRunAt)
        assertTrue("scheduled runs never write chat timeline rows", fixture.chat.timeline().isEmpty())
        assertTrue("scheduled runs never queue Director prompts", fixture.pendingDao.getAll().isEmpty())

        val request = fixture.gateway.requests.single()
        assertEquals("opencode-go", request.providerId)
        assertEquals("deepseek-v4.1-flash", request.modelId)
        assertEquals("low", request.reasoningEffort)
        assertEquals("oc-key", request.apiKey)
        assertEquals(setOf("project", "agent", "memory", "web"), request.toolNames.toSet())
        val system = request.messages.firstContent("system")
        assertTrue(system.contains(SCHEDULED_AGENT_SYSTEM_PROMPT))
        val user = request.messages.firstContent("user")
        assertTrue(user.contains("Nightly review"))
        assertTrue(user.contains("Review open tasks"))
    }

    @Test
    fun runnerMarksErrorWhenNoModelKeyIsSaved() = runBlocking {
        val fixture = RunnerFixture()
        val schedule = fixture.schedules.add(
            ScheduleEntry(
                name = "Project run",
                prompt = "Check the project",
                kind = ScheduleEntry.KIND_INTERVAL,
                everyMinutes = 60,
                projectId = "missing-proj",
            ),
        )
        val dueAt = fixture.now + 60 * 60_000L
        fixture.now = dueAt
        assertEquals(1, fixture.runner.runDueSchedules(dueAt))
        val failed = fixture.schedules.get(schedule.id)!!
        assertEquals(ScheduleEntry.STATUS_ERROR, failed.lastStatus)
        assertEquals("未配置模型 API 密钥，无法运行定时任务", failed.lastReport)
        assertEquals(dueAt, failed.lastRunAt)
        assertTrue("model must not be called without a key", fixture.gateway.requests.isEmpty())
        assertTrue(fixture.chat.timeline().isEmpty())
        assertTrue(fixture.pendingDao.getAll().isEmpty())
    }

    @Test
    fun runnerContinuesAfterOneScheduleFails() = runBlocking {
        val fixture = RunnerFixture()
        fixture.settings.saveApiKey("oc-key", ProviderCatalog.OPENCODE_GO)
        val broken = fixture.schedules.add(
            ScheduleEntry(
                name = "Broken",
                prompt = "Fail please",
                kind = ScheduleEntry.KIND_INTERVAL,
                everyMinutes = 60,
            ),
        )
        val healthy = fixture.schedules.add(
            ScheduleEntry(
                name = "Healthy",
                prompt = "Summarize",
                kind = ScheduleEntry.KIND_INTERVAL,
                everyMinutes = 60,
            ),
        )
        val dueAt = fixture.now + 60 * 60_000L
        fixture.now = dueAt
        fixture.gateway.failAtRequest = 1
        fixture.gateway.replies = ArrayDeque(listOf(finalCompletion("Healthy report.")))
        assertEquals(2, fixture.runner.runDueSchedules(dueAt))

        val brokenEntry = fixture.schedules.get(broken.id)!!
        assertEquals(ScheduleEntry.STATUS_ERROR, brokenEntry.lastStatus)
        assertTrue(brokenEntry.lastReport.orEmpty().contains("定时任务失败"))
        val healthyEntry = fixture.schedules.get(healthy.id)!!
        assertEquals(ScheduleEntry.STATUS_SUCCESS, healthyEntry.lastStatus)
        assertEquals("Healthy report.", healthyEntry.lastReport)
        assertTrue(fixture.chat.timeline().isEmpty())
    }

    private class RunnerFixture {
        var now = 50_000_000L
        val settings = SettingsStore(
            FakeSettingsDao(),
            SecretBox(JvmAesGcmCipher(KeyGenerator.getInstance("AES").apply { init(256) }.generateKey())),
        )
        val schedules = ScheduleStore(settings) { this.now }
        val memory = MemoryStore(FakeMemoryDao(), settings, { this.now })
        val pendingDao = FakePendingPromptDao()
        val chat = ChatStore(FakeTimelineDao(), pendingDao, FakeTriggerDao(), InlineTestRunner) { this.now }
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
        val agent = ScheduledTaskAgent(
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
        )
        val runner = ScheduledTaskRunnerImpl(schedules, agent, clock = { this.now })
    }

    private fun tools(
        settings: SettingsStore,
        schedules: ScheduleStore,
    ): DirectorTools = DirectorTools(
        todos = TodoStore(FakeTodoDao()) { 10_000L },
        settings = settings,
        memory = MemoryStore(FakeMemoryDao(), settings, { 10_000L }),
        cache = FakeNodeDataStore(paired = null),
        workers = WorkerSummaryStore(),
        gateway = FakeNodeGateway(),
        directorGateway = FakeKimiGateway(),
        chat = ChatStore(FakeTimelineDao(), FakePendingPromptDao(), FakeTriggerDao(), InlineTestRunner) { 10_000L },
        clock = { 10_000L },
        schedules = schedules,
    )

    private fun finalCompletion(content: String) = ModelCompletion(
        content = content,
        reasoning = null,
        toolCalls = emptyList(),
        usage = TokenUsage(promptTokens = 50, completionTokens = 5, totalTokens = 55),
        finishReason = "stop",
    )

    private fun JsonArray.firstContent(role: String): String =
        map { it.jsonObject }
            .first { it["role"]?.jsonPrimitive?.content == role }["content"]!!
            .jsonPrimitive.content

    private fun parse(raw: String): JsonObject = NodeJson.parseToJsonElement(raw) as JsonObject
}
