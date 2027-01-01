package app.collab.schedule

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
import app.collab.director.DirectorTools
import app.collab.director.ScriptedAgentGateway
import app.collab.model.ModelCompletion
import app.collab.model.ModelToolCall
import app.collab.model.ProjectInfo
import app.collab.net.NodeJson
import app.collab.provider.ProviderCatalog
import app.collab.storage.JvmAesGcmCipher
import app.collab.storage.SecretBox
import app.collab.testPairedNode
import javax.crypto.KeyGenerator
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ScheduledTaskAgentTest {
    private class Fixture {
        val settings: SettingsStore = SettingsStore(
            FakeSettingsDao(),
            SecretBox(JvmAesGcmCipher(KeyGenerator.getInstance("AES").apply { init(256) }.generateKey())),
        )
        val memory = MemoryStore(FakeMemoryDao(), settings, { 10_000L })
        val gateway = ScriptedAgentGateway()
        val projects = listOf(ProjectInfo("p1", "App", "/work", 0))
        val nodeGateway = FakeNodeGateway().apply { this.projects = projects }
        val nodeData = FakeNodeDataStore(paired = testPairedNode()).also { data ->
            data.catalog.replace("node-1", projects, emptyList())
        }
        val pendingDao = FakePendingPromptDao()
        val chat = ChatStore(FakeTimelineDao(), pendingDao, FakeTriggerDao(), InlineTestRunner) { 10_000L }
        val tools = DirectorTools(
            todos = TodoStore(FakeTodoDao()) { 10_000L },
            settings = settings,
            memory = memory,
            cache = nodeData,
            workers = WorkerSummaryStore(),
            gateway = nodeGateway,
            directorGateway = gateway,
            chat = chat,
            clock = { 10_000L },
            schedules = ScheduleStore(settings) { 10_000L },
        )

        fun agent(maxRounds: Int = 16): ScheduledTaskAgent = ScheduledTaskAgent(
            settings = settings,
            gateway = gateway,
            directorTools = tools,
            consolidationAgent = MemoryConsolidationAgent(
                settings = settings,
                memory = memory,
                gateway = gateway,
                clock = { 10_000L },
            ),
            clock = { 10_000L },
            maxRounds = maxRounds,
        )
    }

    @Test
    fun builtinScheduleDelegatesToConsolidationAgent() = runBlocking {
        val fixture = Fixture()
        fixture.settings.saveApiKey("oc-key", ProviderCatalog.OPENCODE_GO)
        fixture.memory.write("stale", "old fact", null)
        fixture.gateway.replies = ArrayDeque(
            listOf(
                toolCompletion(
                    ModelToolCall(
                        id = "f1",
                        name = "memory",
                        arguments = """{"action":"forget","scope":"global","keys":["stale"]}""",
                    ),
                ),
                finalCompletion("已清理过期条目。"),
            ),
        )
        val entry = ScheduleEntry(
            id = "builtin",
            name = "Consolidate memory",
            prompt = ScheduleStore.BUILTIN_CONSOLIDATE_PROMPT,
            kind = ScheduleEntry.KIND_DAILY,
            localTime = "03:30",
            builtin = true,
        )
        val result = fixture.agent().run(entry)
        assertTrue(result.success)
        assertEquals(1, result.toolCalls)
        assertTrue(result.report.contains("清理 1 条"))
        assertTrue(fixture.memory.snapshot().global.isEmpty())
        val request = fixture.gateway.requests.first()
        assertEquals(listOf("memory"), request.toolNames)
        assertEquals("opencode-go", request.providerId)
        assertEquals("deepseek-v4.1-flash", request.modelId)
        assertEquals("low", request.reasoningEffort)
        assertTrue(request.messages.firstContent("system").contains(MEMORY_CONSOLIDATION_SYSTEM_PROMPT))
        assertTrue(
            request.messages.firstContent("user").contains("请现在整理记忆"),
        )
    }

    @Test
    fun generalScheduleUsesDefaultFlashRouteAndReadOnlyTool() = runBlocking {
        val fixture = Fixture()
        fixture.settings.saveApiKey("oc-key", ProviderCatalog.OPENCODE_GO)
        fixture.gateway.replies = ArrayDeque(
            listOf(
                toolCompletion(
                    ModelToolCall(id = "c1", name = "project", arguments = """{"action":"list"}"""),
                ),
                finalCompletion("检查完成：发现两个项目。"),
            ),
        )
        val entry = ScheduleEntry(
            id = "s1",
            name = "项目巡检",
            prompt = "列出项目并总结",
            kind = ScheduleEntry.KIND_INTERVAL,
            everyMinutes = 60,
            projectId = "p1",
        )
        val result = fixture.agent().run(entry)
        assertTrue(result.success)
        assertEquals("检查完成：发现两个项目。", result.report)
        assertEquals(1, result.toolCalls)
        assertEquals(2, fixture.gateway.requests.size)
        val first = fixture.gateway.requests[0]
        assertEquals("opencode-go", first.providerId)
        assertEquals("deepseek-v4.1-flash", first.modelId)
        assertEquals("low", first.reasoningEffort)
        assertEquals("oc-key", first.apiKey)
        assertEquals(setOf("project", "agent", "memory", "web"), first.toolNames.toSet())
        assertEquals(SCHEDULED_AGENT_SYSTEM_PROMPT, first.messages.firstContent("system"))
        val user = first.messages.firstContent("user")
        assertTrue(user.contains("项目巡检"))
        assertTrue(user.contains("列出项目并总结"))
        assertTrue(user.contains("目标项目 ID: p1"))
        val toolMessages = fixture.gateway.requests[1].messages.role("tool")
        assertEquals(1, toolMessages.size)
        val toolResult = NodeJson.parseToJsonElement(toolMessages.single()["content"]!!.jsonPrimitive.content)
            .jsonObject
        assertTrue(toolResult.containsKey("projects"))
        assertTrue("scheduled agent must not touch the chat timeline", fixture.chat.timeline().isEmpty())
        assertTrue("scheduled agent must not queue Director prompts", fixture.pendingDao.getAll().isEmpty())
    }

    @Test
    fun customModelSavedInSettingsIsHonored() = runBlocking {
        val fixture = Fixture()
        fixture.settings.saveApiKey("kimi-key", ProviderCatalog.KIMI_CODE)
        fixture.settings.saveScheduledAgentModel(
            ScheduledAgentModelConfig(
                providerId = ProviderCatalog.KIMI_CODE,
                modelId = ProviderCatalog.KIMI_FLASH_MODEL,
                effort = "high",
            ),
        )
        fixture.gateway.replies = ArrayDeque(listOf(finalCompletion("完成。")))
        val result = fixture.agent().run(generalEntry())
        assertTrue(result.success)
        val request = fixture.gateway.requests.single()
        assertEquals("kimi-code", request.providerId)
        assertEquals("k3.2-flash", request.modelId)
        assertEquals("high", request.reasoningEffort)
        assertEquals("kimi-key", request.apiKey)
    }

    @Test
    fun configuredProviderWithoutKeyFallsBackToOtherProviderFlashLow() = runBlocking {
        val fixture = Fixture()
        fixture.settings.saveApiKey("kimi-key", ProviderCatalog.KIMI_CODE)
        fixture.gateway.replies = ArrayDeque(listOf(finalCompletion("完成。")))
        val result = fixture.agent().run(generalEntry())
        assertTrue(result.success)
        val request = fixture.gateway.requests.single()
        assertEquals("kimi-code", request.providerId)
        assertEquals("k3.2-flash", request.modelId)
        assertEquals("low", request.reasoningEffort)

        val reverse = Fixture()
        reverse.settings.saveApiKey("oc-key", ProviderCatalog.OPENCODE_GO)
        reverse.settings.saveScheduledAgentModel(
            ScheduledAgentModelConfig(
                providerId = ProviderCatalog.KIMI_CODE,
                modelId = ProviderCatalog.KIMI_MODEL,
                effort = "max",
            ),
        )
        reverse.gateway.replies = ArrayDeque(listOf(finalCompletion("完成。")))
        assertTrue(reverse.agent().run(generalEntry()).success)
        val reverseRequest = reverse.gateway.requests.single()
        assertEquals("opencode-go", reverseRequest.providerId)
        assertEquals("deepseek-v4.1-flash", reverseRequest.modelId)
        assertEquals("low", reverseRequest.reasoningEffort)
    }

    @Test
    fun noApiKeysReturnsErrorWithoutCallingGateway() = runBlocking {
        val fixture = Fixture()
        val result = fixture.agent().run(generalEntry())
        assertFalse(result.success)
        assertEquals("未配置模型 API 密钥，无法运行定时任务", result.report)
        assertEquals(0, result.toolCalls)
        assertTrue(fixture.gateway.requests.isEmpty())

        fixture.memory.write("fact", "durable fact", null)
        val builtin = fixture.agent().run(
            ScheduleEntry(
                id = "builtin",
                name = "Consolidate memory",
                prompt = ScheduleStore.BUILTIN_CONSOLIDATE_PROMPT,
                kind = ScheduleEntry.KIND_DAILY,
                localTime = "03:30",
                builtin = true,
            ),
        )
        assertFalse(builtin.success)
        assertEquals("未配置模型 API 密钥，无法整理记忆", builtin.report)
        assertTrue(fixture.gateway.requests.isEmpty())
    }

    @Test
    fun whitelistBlocksMutatingAndMalformedToolCalls() = runBlocking {
        val fixture = Fixture()
        fixture.settings.saveApiKey("oc-key", ProviderCatalog.OPENCODE_GO)
        fixture.gateway.replies = ArrayDeque(
            listOf(
                toolCompletion(
                    ModelToolCall(
                        id = "bad-task",
                        name = "task",
                        arguments = """{"action":"start","projectId":"p1","name":"x","brief":"y"}""",
                    ),
                    ModelToolCall(
                        id = "bad-memory",
                        name = "memory",
                        arguments = """{"action":"write","key":"k","value":"v"}""",
                    ),
                    ModelToolCall(
                        id = "bad-args",
                        name = "project",
                        arguments = """{not-json""",
                    ),
                    ModelToolCall(
                        id = "ok-project",
                        name = "project",
                        arguments = """{"action":"list"}""",
                    ),
                ),
                finalCompletion("Done."),
            ),
        )
        val result = fixture.agent().run(generalEntry())
        assertTrue(result.success)
        assertEquals(4, result.toolCalls)
        assertTrue("blocked task.start must not create a worker", fixture.nodeGateway.workerCreateRequests.isEmpty())
        assertTrue("blocked memory.write must not store anything", fixture.memory.snapshot().global.isEmpty())
        assertTrue(fixture.memory.snapshot().projects.isEmpty())

        val toolResults = fixture.gateway.requests[1].messages.role("tool")
        assertEquals(4, toolResults.size)
        for (index in 0..2) {
            val body = NodeJson.parseToJsonElement(toolResults[index]["content"]!!.jsonPrimitive.content)
                .jsonObject
            val error = body["error"]!!.jsonObject
            assertEquals("tool_not_allowed", error["code"]!!.jsonPrimitive.content)
        }
        val allowedBody = NodeJson.parseToJsonElement(
            toolResults[3]["content"]!!.jsonPrimitive.content,
        ).jsonObject
        assertTrue(allowedBody.containsKey("projects"))
    }

    @Test
    fun backgroundToolCallsDoNotMutateDirectorProjectScope() = runBlocking {
        val fixture = Fixture()
        fixture.settings.saveApiKey("oc-key", ProviderCatalog.OPENCODE_GO)
        fixture.tools.execute(
            ModelToolCall(
                id = "director-read",
                name = "memory",
                arguments = """{"action":"read","projectId":"director-proj"}""",
            ),
            "assistant:director:0",
        )
        assertEquals("director-proj", fixture.tools.currentProjectId)

        fixture.gateway.replies = ArrayDeque(
            listOf(
                toolCompletion(
                    ModelToolCall(
                        id = "bg-read",
                        name = "memory",
                        arguments = """{"action":"read","projectId":"background-proj"}""",
                    ),
                ),
                finalCompletion("Done."),
            ),
        )
        val result = fixture.agent().run(generalEntry().copy(projectId = "background-proj"))
        assertTrue(result.success)
        assertEquals(1, result.toolCalls)
        assertEquals(
            "background tool calls must not change Director memory scope",
            "director-proj",
            fixture.tools.currentProjectId,
        )
    }

    @Test
    fun toolLoopRespectsMaxRoundsBound() = runBlocking {
        val fixture = Fixture()
        fixture.settings.saveApiKey("oc-key", ProviderCatalog.OPENCODE_GO)
        fixture.gateway.replies = ArrayDeque(
            listOf(
                toolCompletion(ModelToolCall(id = "c1", name = "project", arguments = """{"action":"list"}""")),
                toolCompletion(ModelToolCall(id = "c2", name = "project", arguments = """{"action":"list"}""")),
                finalCompletion("should not be requested"),
            ),
        )
        val result = fixture.agent(maxRounds = 2).run(generalEntry())
        assertFalse(result.success)
        assertTrue(result.report.contains("最大轮次上限（2 轮）"))
        assertEquals(2, result.toolCalls)
        assertEquals(2, fixture.gateway.requests.size)
    }

    private fun generalEntry() = ScheduleEntry(
        id = "s1",
        name = "巡检",
        prompt = "检查项目状态",
        kind = ScheduleEntry.KIND_INTERVAL,
        everyMinutes = 60,
    )

    private fun toolCompletion(vararg calls: ModelToolCall) = ModelCompletion(
        content = null,
        reasoning = "Calling tools.",
        toolCalls = calls.toList(),
        usage = null,
        finishReason = "tool_calls",
    )

    private fun finalCompletion(content: String) = ModelCompletion(
        content = content,
        reasoning = null,
        toolCalls = emptyList(),
        usage = null,
        finishReason = "stop",
    )

    private fun JsonArray.role(role: String): List<JsonObject> =
        map { it.jsonObject }.filter { it["role"]?.jsonPrimitive?.content == role }

    private fun JsonArray.firstContent(role: String): String =
        role(role).first()["content"]!!.jsonPrimitive.content
}
