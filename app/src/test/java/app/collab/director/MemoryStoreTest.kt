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
import app.collab.data.SettingsStore
import app.collab.data.TodoStore
import app.collab.data.WorkerSummaryStore
import app.collab.model.ModelCompletion
import app.collab.model.ModelToolCall
import app.collab.model.TokenUsage
import app.collab.net.NodeJson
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
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

class MemoryStoreTest {
    private fun settings(dao: FakeSettingsDao): SettingsStore = SettingsStore(
        dao,
        SecretBox(JvmAesGcmCipher(KeyGenerator.getInstance("AES").apply { init(256) }.generateKey())),
    )

    @Test
    fun memoryPersistsAcrossInstancesAndEnforcesEntryValueAndInjectionBounds() = runBlocking {
        val dao = FakeSettingsDao()
        val memoryDao = FakeMemoryDao()
        var now = 1_000L
        val store = MemoryStore(memoryDao, settings(dao), { now++ })
        store.write("prefers", "tabs over spaces", null)
        store.write("module", "billing", "proj-a")

        var writeClock = 1_000L
        val reloaded = MemoryStore(memoryDao, settings(dao), { writeClock++ })
        assertEquals("tabs over spaces", reloaded.snapshot().global.single().value)
        assertEquals("billing", reloaded.snapshot().projects.getValue("proj-a").single().value)
        val listed = reloaded.list("proj-a")
        assertEquals(setOf("prefers", "module"), listed.map { it.entry.key }.toSet())
        assertEquals(listOf("prefers"), reloaded.list(null).map { it.entry.key })

        val tooLarge = runCatching { reloaded.write("big", "x".repeat(1025), null) }
        assertTrue("value over 1 KiB is rejected", tooLarge.isFailure)
        val blankKey = runCatching { reloaded.write(" ", "v", null) }
        assertTrue("blank key is rejected", blankKey.isFailure)

        for (index in 0 until 105) {
            reloaded.write("key-$index", "value-$index", null)
        }
        val global = reloaded.snapshot().global
        assertEquals(106, global.size)
        assertTrue("no entry cap drops oldest", global.any { it.key == "key-0" })
        assertTrue("newest entry kept", global.any { it.key == "key-104" })
        assertTrue("pre-existing entry kept", global.any { it.key == "prefers" })

        val forgetMissing = reloaded.forget("missing", null)
        assertFalse(forgetMissing)
        assertTrue(reloaded.forget("module", "proj-a"))
        assertTrue(reloaded.snapshot().projects["proj-a"].orEmpty().isEmpty())
    }

    @Test
    fun memoryInjectionIsBoundedAndDropsOldestEntries() = runBlocking {
        val dao = FakeSettingsDao()
        var now = 1_000L
        val store = MemoryStore(FakeMemoryDao(), settings(dao), { now++ })
        for (index in 0 until 40) {
            store.write("k$index", "v".repeat(120), null)
        }
        val section = store.injection(null)
        assertTrue("section keeps header", section.startsWith("## Memory"))
        assertTrue("section stays within 2 KiB", section.length <= MemoryStore.MAX_INJECTION_CHARS)
        assertTrue("newest entries stay", section.contains("- k39: "))
        assertFalse("oldest entries are dropped", section.contains("- k0: "))

        val projectSection = store.injection("proj-a")
        assertFalse("no project entries means no extra lines", projectSection.contains("[proj-a]"))
        store.write("p", "project fact", "proj-a")
        assertTrue(store.injection("proj-a").contains("- [proj-a] p: project fact"))
        assertFalse(store.injection("other").contains("[proj-a]"))
    }

    @Test
    fun memoryToolsWriteListAndForgetThroughStrictToolBoundary() = runBlocking {
        val dao = FakeSettingsDao()
        val store = MemoryStore(FakeMemoryDao(), settings(dao), { 5_000L })
        val tools = DirectorTools(
            todos = TodoStore(FakeTodoDao()) { 5_000L },
            settings = settings(dao),
            cache = FakeNodeDataStore(paired = null),
            workers = WorkerSummaryStore(),
            gateway = FakeNodeGateway(),
            directorGateway = FakeKimiGateway(),
            chat = ChatStore(FakeTimelineDao(), FakePendingPromptDao(), FakeTriggerDao(), InlineTestRunner) { 5_000L },
            clock = { 5_000L },
            memory = store,
        )
        val write = tools.execute(
            ModelToolCall(
                "m1",
                "memory",
                """{"action":"write","key":"style","value":"short answers"}""",
            ),
            "assistant:1",
        )
        assertEquals("short answers", parse(write)["memory"]!!.jsonObject["value"]!!.jsonPrimitive.content)
        assertEquals(MemoryStore.SOURCE_ASSISTANT, store.snapshot().global.first().source)
        val blockedWrite = tools.execute(
            ModelToolCall("mw", "memory", """{"action":"write","key":"noise","value":"task result"}"""),
            "assistant:worker:1",
            allowMemoryWrite = false,
        )
        assertEquals(
            "memory_write_disabled",
            parse(blockedWrite)["error"]!!.jsonObject["code"]!!.jsonPrimitive.content,
        )
        assertEquals("short answers", store.snapshot().global.first().value)
        val readWhileWriteDisabled = tools.execute(
            ModelToolCall("mr", "memory", """{"action":"read"}"""),
            "assistant:worker:1",
            allowMemoryWrite = false,
        )
        assertEquals(1, parse(readWhileWriteDisabled)["memories"]!!.jsonArray.size)
        tools.execute(
            ModelToolCall(
                "m2",
                "memory",
                """{"action":"write","key":"pkey","value":"project fact","projectId":"proj-a"}""",
            ),
            "assistant:1",
        )
        val listAll = tools.execute(
            ModelToolCall("m3", "memory", """{"action":"read"}"""),
            "assistant:1",
        )
        assertEquals(1, parse(listAll)["memories"]!!.jsonArray.size)
        val listProject = tools.execute(
            ModelToolCall("m4", "memory", """{"action":"read","projectId":"proj-a"}"""),
            "assistant:1",
        )
        assertEquals(2, parse(listProject)["memories"]!!.jsonArray.size)

        val forgotten = tools.execute(
            ModelToolCall(
                "m5",
                "memory",
                """{"action":"forget","key":"pkey","projectId":"proj-a"}""",
            ),
            "assistant:1",
        )
        assertTrue(parse(forgotten)["deleted"]!!.jsonPrimitive.content.toBoolean())
        val missing = tools.execute(
            ModelToolCall("m6", "memory", """{"action":"forget","key":"nope"}"""),
            "assistant:1",
        )
        assertEquals("not_found", parse(missing)["error"]!!.jsonObject["code"]!!.jsonPrimitive.content)
    }

    @Test
    fun engineInjectsMemoryAtEachRoundAndUpdatesAfterMemoryTools() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            val dao = FakeSettingsDao()
            val settings = settings(dao)
            settings.saveApiKey("key")
            val memory = MemoryStore(FakeMemoryDao(), settings, { 9_000L })
            memory.write("global-fact", "repo uses Compose", null)
            val pendingDao = FakePendingPromptDao()
            val chat = ChatStore(FakeTimelineDao(), pendingDao, FakeTriggerDao(), InlineTestRunner) { 9_000L }
            val context = ContextStore(EngineFakeContextDao(), InlineTestRunner) { 9_000L }
            val kimi = ScriptedKimiGateway(
                listOf(
                    ModelCompletion(
                        content = null,
                        reasoning = "Remember the project fact.",
                        toolCalls = listOf(
                            ModelToolCall(
                                id = "call-mem",
                                name = "memory",
                                arguments = """{"action":"write","key":"project-fact","value":"billing uses cents","projectId":"proj-a"}""",
                            ),
                        ),
                        usage = TokenUsage(promptTokens = 100, completionTokens = 10, totalTokens = 110),
                        finishReason = "tool_calls",
                    ),
                    ModelCompletion(
                        content = "Saved.",
                        reasoning = null,
                        toolCalls = emptyList(),
                        usage = TokenUsage(promptTokens = 120, completionTokens = 5, totalTokens = 125),
                        finishReason = "stop",
                    ),
                ),
            )
            val tools = DirectorTools(
                todos = TodoStore(FakeTodoDao()) { 9_000L },
                settings = settings,
                cache = FakeNodeDataStore(paired = null),
                workers = WorkerSummaryStore(),
                gateway = FakeNodeGateway(),
                directorGateway = kimi,
                chat = chat,
                clock = { 9_000L },
                memory = memory,
            )
            val engine = DirectorEngine(
                scope = scope,
                chat = chat,
                contextStore = context,
                settings = settings,
                tools = tools,
                gateway = kimi,
                clock = { 9_000L },
            )
            val promptId = ChatStore.newPromptId()
            chat.appendUserPrompt(promptId, "Remember the billing fact")
            engine.enqueuePrompt(promptId)
            withTimeout(5_000) {
                while (pendingDao.getById(promptId)?.status != ChatStore.PROMPT_DONE ||
                    engine.state.value.running
                ) {
                    delay(10)
                }
            }
            assertEquals(2, kimi.requests.size)
            val firstSystem = kimi.requests[0].second.first().jsonObject["content"]!!.jsonPrimitive.content
            assertTrue(firstSystem.contains("## Memory"))
            assertTrue(firstSystem.contains("- global-fact: repo uses Compose"))
            assertFalse("project memory is written during the first round", firstSystem.contains("project-fact"))

            val secondSystem = kimi.requests[1].second.first().jsonObject["content"]!!.jsonPrimitive.content
            assertTrue("memory updates between rounds", secondSystem.contains("- [proj-a] project-fact: billing uses cents"))
            assertTrue(secondSystem.contains("- global-fact: repo uses Compose"))
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun directedSystemPromptOmitsMemoryWhenEmptyAndAppendsWhenPresent() {
        val noMemory = DirectorPrompt.systemPrompt(directorToolSpecs())
        assertFalse(noMemory.contains("## Memory"))
        val withMemory = DirectorPrompt.systemPrompt(directorToolSpecs(), "## Memory\n- k: v")
        assertTrue(withMemory.endsWith("## Memory\n- k: v"))
        assertNotNull(withMemory)
    }

    private fun parse(raw: String): JsonObject = NodeJson.parseToJsonElement(raw) as JsonObject
}
