package app.collab.director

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
import app.collab.data.ScheduleStore
import app.collab.data.SettingsStore
import app.collab.data.TodoStore
import app.collab.data.WorkerSummaryStore
import app.collab.model.ModelCompletion
import app.collab.model.ModelToolCall
import app.collab.model.TokenUsage
import app.collab.net.NodeJson
import app.collab.schedule.ScheduleEntry
import app.collab.schedule.ScheduleEvaluator
import app.collab.storage.JvmAesGcmCipher
import app.collab.storage.SecretBox
import java.time.ZoneId
import java.time.ZonedDateTime
import javax.crypto.KeyGenerator
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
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
        val started = reloaded.markStarted(added.id, now)!!
        assertEquals(now, started.lastRunAt)
        assertEquals(ScheduleEntry.STATUS_RUNNING, started.lastStatus)
        assertEquals(now + 30 * 60_000L, started.nextRunAt)
        assertFalse(reloaded.due(now).any { it.id == added.id })
        reloaded.markStatus(added.id, ScheduleEntry.STATUS_SUCCESS, "All good.")
        assertEquals(ScheduleEntry.STATUS_SUCCESS, reloaded.get(added.id)?.lastStatus)
        assertEquals("All good.", reloaded.get(added.id)?.lastReport)
        reloaded.markStatus(added.id, ScheduleEntry.STATUS_ERROR, "x".repeat(5_000))
        assertEquals(ScheduleEntry.MAX_REPORT_CHARS, reloaded.get(added.id)?.lastReport?.length)
        reloaded.markStatus(added.id, ScheduleEntry.STATUS_SUCCESS, "All good.")

        val disabled = reloaded.setEnabled(added.id, false)!!
        assertFalse(disabled.enabled)
        assertNull(disabled.nextRunAt)
        assertTrue(reloaded.cancel(added.id))
        assertNull(reloaded.get(added.id))
        assertTrue(reloaded.snapshot().any { it.id == ScheduleStore.BUILTIN_CONSOLIDATE_ID })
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
        assertNotNull(schedules.get(ScheduleStore.BUILTIN_CONSOLIDATE_ID))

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
    fun runScheduledPromptMarksLastRunAndShowsScheduleBadge() = runBlocking {
        val fixture = ScheduleEngineFixture()
        try {
            val schedule = fixture.schedules.add(
                ScheduleEntry(
                    name = "Nightly review",
                    prompt = "Review open tasks",
                    kind = ScheduleEntry.KIND_INTERVAL,
                    everyMinutes = 60,
                ),
            )
            fixture.kimi.script = listOf(finalCompletion("Reviewed."))
            assertTrue(fixture.engine.runScheduledPrompt(schedule.id))
            awaitScheduleStatus(fixture.schedules, schedule.id, ScheduleEntry.STATUS_SUCCESS)
            val updated = fixture.schedules.get(schedule.id)!!
            assertEquals(fixture.now, updated.lastRunAt)
            assertEquals(ScheduleEntry.STATUS_SUCCESS, updated.lastStatus)
            assertEquals("Reviewed.", updated.lastReport)
            assertNotNull(updated.nextRunAt)

            val timeline = fixture.chat.timeline()
            val scheduledRow = timeline.first { it.kind == ChatStore.KIND_SCHEDULE }
            assertEquals(ChatStore.ROLE_USER, scheduledRow.role)
            assertEquals(schedule.id, scheduledRow.refId)
            assertEquals("Nightly review", scheduledRow.title)
            assertTrue(scheduledRow.content.startsWith("(定时任务 Nightly review)"))
            assertTrue(scheduledRow.content.contains("Review open tasks"))
            assertTrue(timeline.any { it.role == ChatStore.ROLE_ASSISTANT && it.content == "Reviewed." })
            // The model sees the prefixed scheduled prompt as the user message.
            val userMessage = fixture.kimi.requests.single().second
                .first { it.jsonObject["role"]?.jsonPrimitive?.content == "user" }
            assertTrue(userMessage.jsonObject["content"]!!.jsonPrimitive.content.contains("Review open tasks"))
        } finally {
            fixture.close()
        }
    }

    @Test
    fun runScheduledPromptEndsWithBoundedErrorWhenProjectUnavailable() = runBlocking {
        val fixture = ScheduleEngineFixture()
        try {
            val schedule = fixture.schedules.add(
                ScheduleEntry(
                    name = "Project run",
                    prompt = "Check the project",
                    kind = ScheduleEntry.KIND_INTERVAL,
                    everyMinutes = 60,
                    projectId = "missing-proj",
                ),
            )
            assertTrue(fixture.engine.runScheduledPrompt(schedule.id))
            awaitScheduleStatus(fixture.schedules, schedule.id, ScheduleEntry.STATUS_ERROR)
            assertTrue("model must not be called when target is unavailable", fixture.kimi.requests.isEmpty())
            val failed = fixture.schedules.get(schedule.id)!!
            assertTrue(failed.lastReport.orEmpty().contains("unavailable"))
            val timeline = fixture.chat.timeline()
            val promptRow = timeline.first { it.kind == ChatStore.KIND_SCHEDULE }
            val errorRow = timeline.firstOrNull { it.id == "error:${promptRow.id}" }
            assertNotNull("unavailable schedule writes a bounded error row", errorRow)
            assertTrue(errorRow!!.content.length <= 600)
            assertTrue(errorRow.content.contains("unavailable"))
            assertEquals(ChatStore.STATUS_ERROR, errorRow.status)
        } finally {
            fixture.close()
        }
    }

    private class ScheduleEngineFixture {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val now = 50_000_000L
        val settingsDao = FakeSettingsDao()
        val settings = SettingsStore(
            settingsDao,
            SecretBox(JvmAesGcmCipher(KeyGenerator.getInstance("AES").apply { init(256) }.generateKey())),
        )
        val schedules = ScheduleStore(settings) { now }
        val pendingDao = FakePendingPromptDao()
        val chat = ChatStore(FakeTimelineDao(), pendingDao, FakeTriggerDao(), InlineTestRunner) { now }
        val context = ContextStore(EngineFakeContextDao(), InlineTestRunner) { now }
        val kimi = MutableScriptKimiGateway()
        val tools = DirectorTools(
            todos = TodoStore(FakeTodoDao()) { now },
            settings = settings,
            memory = testMemoryStore(settings, { now }),
            cache = FakeNodeDataStore(paired = null),
            workers = WorkerSummaryStore(),
            gateway = FakeNodeGateway(),
            directorGateway = kimi,
            chat = chat,
            clock = { now },
            schedules = schedules,
        )
        val engine = DirectorEngine(
            scope = scope,
            chat = chat,
            contextStore = context,
            settings = settings,
            tools = tools,
            gateway = kimi,
            clock = { now },
            schedules = schedules,
        )

        init {
            runBlocking { settings.saveApiKey("test-key") }
        }

        fun close() {
            scope.cancel()
        }
    }

    private suspend fun awaitScheduleStatus(
        schedules: ScheduleStore,
        id: String,
        status: String,
    ) {
        withTimeout(5_000) {
            while (schedules.get(id)?.lastStatus != status) delay(10)
        }
    }

    private fun tools(
        settings: SettingsStore,
        schedules: ScheduleStore,
    ): DirectorTools = DirectorTools(
        todos = TodoStore(FakeTodoDao()) { 10_000L },
        settings = settings,
        memory = testMemoryStore(settings, { 10_000L }),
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

    private fun parse(raw: String): JsonObject = NodeJson.parseToJsonElement(raw) as JsonObject
}
