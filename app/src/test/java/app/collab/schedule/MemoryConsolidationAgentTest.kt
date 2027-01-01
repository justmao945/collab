package app.collab.schedule

import app.collab.FakeMemoryDao
import app.collab.FakeSettingsDao
import app.collab.data.MemoryStore
import app.collab.data.SettingsStore
import app.collab.director.ScriptedAgentGateway
import app.collab.model.ModelCompletion
import app.collab.model.ModelToolCall
import app.collab.net.NodeJson
import app.collab.provider.ProviderCatalog
import app.collab.storage.JvmAesGcmCipher
import app.collab.storage.SecretBox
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

class MemoryConsolidationAgentTest {
    private class Fixture {
        val settings = SettingsStore(
            FakeSettingsDao(),
            SecretBox(JvmAesGcmCipher(KeyGenerator.getInstance("AES").apply { init(256) }.generateKey())),
        )
        val memoryDao = FakeMemoryDao()
        val memory = MemoryStore(memoryDao, settings, { 100_000L })
        val gateway = ScriptedAgentGateway()

        fun agent(maxRounds: Int = 24): MemoryConsolidationAgent = MemoryConsolidationAgent(
            settings = settings,
            memory = memory,
            gateway = gateway,
            clock = { 100_000L },
            maxRounds = maxRounds,
        )
    }

    @Test
    fun consolidatesWithinScopeWithRealCountsAndIgnoresModelBogusNumbers() = runBlocking {
        val fixture = Fixture()
        fixture.settings.saveApiKey("oc-key", ProviderCatalog.OPENCODE_GO)
        fixture.memory.write("a", "global a", null)
        fixture.memory.write("b", "global b", null)
        fixture.memory.write("stale", "old global", null)
        fixture.memory.write("a", "proj a", "projectA")
        fixture.memory.write("b", "proj b", "projectA")
        fixture.memory.write("b", "projB b", "projectB")
        fixture.gateway.replies = ArrayDeque(
            listOf(
                toolCompletion(
                    ModelToolCall(id = "l1", name = "memory", arguments = """{"action":"list"}"""),
                ),
                toolCompletion(
                    ModelToolCall(
                        id = "m1",
                        name = "memory",
                        arguments = """{"action":"merge","scope":"projectA","keys":["a","b"],"into":"a","value":"merged A","kind":"fact","importance":4}""",
                    ),
                    ModelToolCall(
                        id = "f1",
                        name = "memory",
                        arguments = """{"action":"forget","scope":"global","keys":["stale"]}""",
                    ),
                ),
                finalCompletion("我合并了 999 条，清理了 888 条。"),
            ),
        )
        val result = fixture.agent().consolidate()
        assertTrue(result.success)
        assertEquals(1, result.merges)
        assertEquals(1, result.removedKeys)
        assertEquals(0, result.written)
        assertEquals(1, result.forgotten)
        assertEquals(3, result.toolCalls)
        assertEquals("DeepSeek V4.1 Flash", result.modelLabel)
        assertTrue(result.report.contains("合并 1 组（减少 1 条）"))
        assertTrue(result.report.contains("更新/归一 0 条"))
        assertTrue(result.report.contains("清理 1 条"))
        assertFalse("model bogus numbers must not leak into the report", result.report.contains("999"))
        assertFalse(result.report.contains("888"))

        val snapshot = fixture.memory.snapshot()
        val projectA = snapshot.projects.getValue("projectA")
        assertEquals("merged A", projectA.first { it.key == "a" }.value)
        assertEquals(4, projectA.first { it.key == "a" }.importance)
        assertFalse(projectA.any { it.key == "b" })
        assertEquals("projB b", snapshot.projects.getValue("projectB").first { it.key == "b" }.value)
        assertEquals("global a", snapshot.global.first { it.key == "a" }.value)
        assertEquals("global b", snapshot.global.first { it.key == "b" }.value)
        assertFalse(snapshot.global.any { it.key == "stale" })
        assertEquals("consolidation never wipes the table", 0, fixture.memoryDao.clearAllCalls)

        val request = fixture.gateway.requests.first()
        assertEquals("opencode-go", request.providerId)
        assertEquals("deepseek-v4.1-flash", request.modelId)
        assertEquals("low", request.reasoningEffort)
        assertEquals("memory-consolidation", request.sessionId)
        assertEquals(listOf("memory"), request.toolNames)
        assertTrue(request.messages.firstContent("system").contains(MEMORY_CONSOLIDATION_SYSTEM_PROMPT))
        val listResult = NodeJson.parseToJsonElement(
            fixture.gateway.requests[1].messages.role("tool").first()["content"]!!.jsonPrimitive.content,
        ).jsonObject
        val scopes = listResult["scopes"]!!.jsonObject
        assertEquals("3", scopes["global"]!!.jsonPrimitive.content)
        assertEquals("2", scopes["projectA"]!!.jsonPrimitive.content)
        assertEquals("1", scopes["projectB"]!!.jsonPrimitive.content)
    }

    @Test
    fun mergeInProjectNeverTouchesGlobalSameNamedKeys() = runBlocking {
        val fixture = Fixture()
        fixture.settings.saveApiKey("oc-key", ProviderCatalog.OPENCODE_GO)
        fixture.memory.write("shared", "global value", null)
        fixture.memory.write("b", "global b", null)
        fixture.memory.write("shared", "proj value", "projectA")
        fixture.memory.write("b", "proj b", "projectA")
        fixture.gateway.replies = ArrayDeque(
            listOf(
                toolCompletion(
                    ModelToolCall(
                        id = "m1",
                        name = "memory",
                        arguments = """{"action":"merge","scope":"projectA","keys":["shared","b"],"into":"shared","value":"merged"}""",
                    ),
                ),
                finalCompletion("done"),
            ),
        )
        val result = fixture.agent().consolidate()
        assertTrue(result.success)
        assertEquals(1, result.merges)
        val snapshot = fixture.memory.snapshot()
        assertEquals("global value", snapshot.global.first { it.key == "shared" }.value)
        assertEquals("global b", snapshot.global.first { it.key == "b" }.value)
        val projectA = snapshot.projects.getValue("projectA")
        assertEquals("merged", projectA.first { it.key == "shared" }.value)
        assertFalse(projectA.any { it.key == "b" })
    }

    @Test
    fun mergeWithMissingSourceKeyReturnsErrorAndChangesNothing() = runBlocking {
        val fixture = Fixture()
        fixture.settings.saveApiKey("oc-key", ProviderCatalog.OPENCODE_GO)
        fixture.memory.write("a", "value a", "projectA")
        fixture.memory.write("b", "value b", "projectA")
        val before = fixture.memory.snapshot()
        fixture.gateway.replies = ArrayDeque(
            listOf(
                toolCompletion(
                    ModelToolCall(
                        id = "m1",
                        name = "memory",
                        arguments = """{"action":"merge","scope":"projectA","keys":["a","missing"],"into":"a","value":"x"}""",
                    ),
                ),
                finalCompletion("done"),
            ),
        )
        val result = fixture.agent().consolidate()
        assertFalse(result.success)
        assertEquals(0, result.merges)
        assertEquals(0, result.removedKeys)
        assertEquals(1, result.toolCalls)
        assertEquals(before, fixture.memory.snapshot())
        val toolResult = NodeJson.parseToJsonElement(
            fixture.gateway.requests[1].messages.role("tool").single()["content"]!!.jsonPrimitive.content,
        ).jsonObject
        assertEquals("false", toolResult["ok"]!!.jsonPrimitive.content)
        assertTrue(toolResult["error"]!!.jsonPrimitive.content.contains("missing"))
    }

    @Test
    fun mutatingActionsWithoutScopeAreRejected() = runBlocking {
        val fixture = Fixture()
        fixture.settings.saveApiKey("oc-key", ProviderCatalog.OPENCODE_GO)
        fixture.memory.write("a", "value a", null)
        val before = fixture.memory.snapshot()
        fixture.gateway.replies = ArrayDeque(
            listOf(
                toolCompletion(
                    ModelToolCall(
                        id = "m1",
                        name = "memory",
                        arguments = """{"action":"merge","keys":["a"],"into":"a","value":"v"}""",
                    ),
                    ModelToolCall(
                        id = "w1",
                        name = "memory",
                        arguments = """{"action":"write","key":"x","value":"v"}""",
                    ),
                    ModelToolCall(
                        id = "f1",
                        name = "memory",
                        arguments = """{"action":"forget","keys":["a"]}""",
                    ),
                ),
                finalCompletion("done"),
            ),
        )
        val result = fixture.agent().consolidate()
        assertFalse(result.success)
        assertEquals(3, result.toolCalls)
        assertEquals(0, result.merges)
        assertEquals(0, result.written)
        assertEquals(0, result.forgotten)
        assertEquals(before, fixture.memory.snapshot())
        val toolResults = fixture.gateway.requests[1].messages.role("tool")
        assertEquals(3, toolResults.size)
        for (message in toolResults) {
            val body = NodeJson.parseToJsonElement(message["content"]!!.jsonPrimitive.content).jsonObject
            assertEquals("scope_required", body["error"]!!.jsonPrimitive.content)
        }
    }

    @Test
    fun emptyStoreMakesNoGatewayCall() = runBlocking {
        val fixture = Fixture()
        val result = fixture.agent().consolidate()
        assertTrue(result.success)
        assertEquals("暂无记忆需要整理", result.report)
        assertEquals(0, result.toolCalls)
        assertEquals("", result.modelLabel)
        assertTrue(fixture.gateway.requests.isEmpty())
    }

    @Test
    fun immediateTextWithZeroToolCallsIsNotSuccess() = runBlocking {
        val fixture = Fixture()
        fixture.settings.saveApiKey("oc-key", ProviderCatalog.OPENCODE_GO)
        fixture.memory.write("a", "value", null)
        fixture.gateway.replies = ArrayDeque(listOf(finalCompletion("我合并了 999 条")))
        val result = fixture.agent().consolidate()
        assertFalse(result.success)
        assertEquals(0, result.toolCalls)
        assertEquals(0, result.merges)
        assertTrue(result.report.contains("未调用"))
        assertFalse(result.report.contains("999"))
        assertEquals(1, fixture.gateway.requests.size)
    }

    @Test
    fun writeAndForgetStayWithinRequestedScope() = runBlocking {
        val fixture = Fixture()
        fixture.settings.saveApiKey("oc-key", ProviderCatalog.OPENCODE_GO)
        fixture.memory.write("x", "global x", null)
        fixture.memory.write("x", "project x", "projectA")
        fixture.memory.write("y", "project y", "projectA")
        fixture.gateway.replies = ArrayDeque(
            listOf(
                toolCompletion(
                    ModelToolCall(
                        id = "w1",
                        name = "memory",
                        arguments = """{"action":"write","scope":"projectA","key":"x","value":"normalized","kind":"preference","importance":5}""",
                    ),
                    ModelToolCall(
                        id = "f1",
                        name = "memory",
                        arguments = """{"action":"forget","scope":"projectA","keys":["y","missing"]}""",
                    ),
                ),
                finalCompletion("done"),
            ),
        )
        val result = fixture.agent().consolidate()
        assertTrue(result.success)
        assertEquals(1, result.written)
        assertEquals(1, result.forgotten)
        assertEquals(2, result.toolCalls)
        val snapshot = fixture.memory.snapshot()
        val updated = snapshot.projects.getValue("projectA").first { it.key == "x" }
        assertEquals("normalized", updated.value)
        assertEquals("preference", updated.kind)
        assertEquals(5, updated.importance)
        assertFalse(snapshot.projects.getValue("projectA").any { it.key == "y" })
        assertEquals("global x", snapshot.global.first { it.key == "x" }.value)
        assertTrue(result.report.contains("更新/归一 1 条"))
        assertTrue(result.report.contains("清理 1 条"))
    }

    @Test
    fun listWithScopeAndSearchUseStrictScope() = runBlocking {
        val fixture = Fixture()
        fixture.settings.saveApiKey("oc-key", ProviderCatalog.OPENCODE_GO)
        fixture.memory.write("shared", "alpha global", null)
        fixture.memory.write("shared", "alpha project", "projectA")
        fixture.memory.write("other", "beta project", "projectA")
        fixture.gateway.replies = ArrayDeque(
            listOf(
                toolCompletion(
                    ModelToolCall(
                        id = "l1",
                        name = "memory",
                        arguments = """{"action":"list","scope":"projectA","limit":1}""",
                    ),
                    ModelToolCall(
                        id = "s1",
                        name = "memory",
                        arguments = """{"action":"search","query":"alpha"}""",
                    ),
                ),
                finalCompletion("done"),
            ),
        )
        val result = fixture.agent().consolidate()
        assertTrue(result.success)
        assertEquals(2, result.toolCalls)
        val toolResults = fixture.gateway.requests[1].messages.role("tool")
        val listed = NodeJson.parseToJsonElement(
            toolResults[0]["content"]!!.jsonPrimitive.content,
        ).jsonObject
        assertEquals("projectA", listed["scope"]!!.jsonPrimitive.content)
        assertEquals("1", listed["returned"]!!.jsonPrimitive.content)
        val searched = NodeJson.parseToJsonElement(
            toolResults[1]["content"]!!.jsonPrimitive.content,
        ).jsonObject
        assertEquals("global", searched["scope"]!!.jsonPrimitive.content)
        val searchItems = searched["items"] as kotlinx.serialization.json.JsonArray
        assertEquals(1, searchItems.size)
        assertEquals(
            "alpha global",
            searchItems.single().jsonObject["value"]!!.jsonPrimitive.content,
        )
    }

    @Test
    fun writeWithOnlyValuePreservesExistingKindAndImportance() = runBlocking {
        val fixture = Fixture()
        fixture.settings.saveApiKey("oc-key", ProviderCatalog.OPENCODE_GO)
        fixture.memory.write("rule", "keep it concise", null, kind = "constraint", importance = 5)
        fixture.gateway.replies = ArrayDeque(
            listOf(
                toolCompletion(
                    ModelToolCall(
                        id = "w1",
                        name = "memory",
                        arguments = """{"action":"write","scope":"global","key":"rule","value":"keep it very concise"}""",
                    ),
                    ModelToolCall(
                        id = "w2",
                        name = "memory",
                        arguments = """{"action":"write","scope":"global","key":"fresh","value":"brand new fact"}""",
                    ),
                ),
                finalCompletion("done"),
            ),
        )
        val result = fixture.agent().consolidate()
        assertTrue(result.success)
        assertEquals(2, result.written)
        val snapshot = fixture.memory.snapshot()
        val updated = snapshot.global.first { it.key == "rule" }
        assertEquals("keep it very concise", updated.value)
        assertEquals("constraint", updated.kind)
        assertEquals(5, updated.importance)
        val fresh = snapshot.global.first { it.key == "fresh" }
        assertEquals("fact", fresh.kind)
        assertEquals(3, fresh.importance)
    }

    @Test
    fun noApiKeysReturnsErrorWithoutGatewayCall() = runBlocking {
        val fixture = Fixture()
        fixture.memory.write("a", "value", null)
        val result = fixture.agent().consolidate()
        assertFalse(result.success)
        assertEquals("未配置模型 API 密钥，无法整理记忆", result.report)
        assertEquals(0, result.toolCalls)
        assertTrue(fixture.gateway.requests.isEmpty())
    }

    private fun toolCompletion(vararg calls: ModelToolCall) = ModelCompletion(
        content = null,
        reasoning = "Working.",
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
