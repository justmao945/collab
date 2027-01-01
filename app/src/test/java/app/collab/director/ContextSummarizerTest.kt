package app.collab.director

import app.collab.FakeSettingsDao
import app.collab.data.SettingsStore
import app.collab.model.ModelCompletion
import app.collab.model.ModelDelta
import app.collab.model.ModelMessage
import app.collab.model.ModelToolCall
import app.collab.model.ToolSpec
import app.collab.net.DirectorGateway
import app.collab.provider.ModelCatalog
import app.collab.provider.ProviderCatalog
import app.collab.schedule.MaintenanceModelTarget
import app.collab.storage.JvmAesGcmCipher
import app.collab.storage.SecretBox
import javax.crypto.KeyGenerator
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

private class SummaryGateway(
    var reply: String? = "## 用户目标\n- ship context compaction",
) : DirectorGateway {
    data class Call(
        val providerId: String,
        val modelId: String,
        val apiKey: String,
        val sessionId: String,
        val messages: JsonArray,
        val tools: List<ToolSpec>,
        val effort: String,
    )

    val calls = mutableListOf<Call>()
    var failure: Throwable? = null
    var wait: CompletableDeferred<Unit>? = null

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
        calls += Call(providerId, modelId, apiKey, sessionId, messages, tools, reasoningEffort)
        wait?.await()
        failure?.let { throw it }
        return ModelCompletion(
            content = reply,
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

    override suspend fun fetch(providerId: String, apiKey: String, url: String): String =
        """{"content":""}"""

    override suspend fun testApiKey(providerId: String, apiKey: String, sessionId: String) = Unit
}

private fun summaryTarget() = MaintenanceModelTarget(
    provider = ProviderCatalog.require(ProviderCatalog.KIMI_CODE),
    model = ModelCatalog.require(ProviderCatalog.KIMI_CODE, ProviderCatalog.KIMI_FLASH_MODEL),
    apiKey = "test-summary-key",
    effort = "low",
)

private fun testSettings(): SettingsStore = SettingsStore(
    FakeSettingsDao(),
    SecretBox(JvmAesGcmCipher(KeyGenerator.getInstance("AES").apply { init(256) }.generateKey())),
)

private fun JsonArray.roleAt(index: Int): String? =
    ((getOrNull(index) as? JsonObject)?.get("role") as? JsonPrimitive)?.content

private fun JsonArray.contentAt(index: Int): String? =
    ((getOrNull(index) as? JsonObject)?.get("content") as? JsonPrimitive)?.content

class ContextSummarizerTest {
    @Test
    fun successSendsSystemAndPlainTextUserWithNoToolsOrToolRoles() = runTest {
        val gateway = SummaryGateway(reply = "  FLATTENED SUMMARY  ")
        val summarizer = LlmContextSummarizer(gateway, testSettings(), resolveTarget = { summaryTarget() })
        val earlier = listOf(
            ModelMessage(
                role = "user",
                content = "请修复上下文压缩",
            ),
            ModelMessage(
                role = "assistant",
                content = "I will inspect the worker",
                toolCalls = listOf(ModelToolCall("c1", "task", """{"action":"status","id":"w1"}""")),
            ),
            ModelMessage(
                role = "tool",
                name = "task",
                toolCallId = "c1",
                content = """{"status":"running"}""",
            ),
        )

        val summary = summarizer.summarize(earlier, "OLD_DIGEST body")

        assertEquals("FLATTENED SUMMARY", summary)
        val call = gateway.calls.single()
        assertEquals(ProviderCatalog.KIMI_CODE, call.providerId)
        assertEquals(ProviderCatalog.KIMI_FLASH_MODEL, call.modelId)
        assertEquals("test-summary-key", call.apiKey)
        assertEquals("low", call.effort)
        assertTrue("summary call must not expose tools", call.tools.isEmpty())
        assertEquals(2, call.messages.size)
        assertEquals("system", call.messages.roleAt(0))
        assertEquals("user", call.messages.roleAt(1))
        val system = call.messages.contentAt(0).orEmpty()
        assertTrue(system.contains(CONTEXT_SUMMARY_MARKER))
        assertTrue(system.contains("用户目标与硬性约束"))
        assertTrue(system.contains("子任务/worker 派发与结论"))
        assertTrue(system.contains("错误教训与避坑"))
        val wire = call.messages.toList()
        assertTrue(
            "only system + user roles may be sent",
            wire.none { (it["role"] as? JsonPrimitive)?.content == "tool" },
        )
        val user = call.messages.contentAt(1).orEmpty()
        assertTrue(user.contains("[用户] 请修复上下文压缩"))
        assertTrue(user.contains("[助手] I will inspect the worker"))
        assertTrue(user.contains("(调用工具: task("))
        assertTrue(user.contains("[工具结果](task)"))
        assertTrue(user.contains("OLD_DIGEST body"))
        assertTrue(user.contains("上一版摘要"))
        assertTrue(user.contains("不要嵌套"))
    }

    @Test
    fun noSavedKeySkipsGatewayAndReturnsNullForLocalFallback() = runTest {
        val gateway = SummaryGateway()
        val settings = testSettings()
        val summarizer = LlmContextSummarizer(gateway, settings)
        assertNull(summarizer.summarize(listOf(ModelMessage(role = "user", content = "hi")), ""))
        assertTrue("no available key must skip the provider call", gateway.calls.isEmpty())
        assertNull(LlmContextSummarizer(gateway, settings, resolveTarget = { null })
            .summarize(listOf(ModelMessage(role = "user", content = "hi")), ""))
        assertTrue(gateway.calls.isEmpty())
    }

    @Test
    fun blankFailureAndTimeoutReturnNullWithRedactedLog() = runTest {
        val gateway = SummaryGateway(reply = "   ")
        val logs = ArrayList<String>()
        val summarizer = LlmContextSummarizer(
            gateway,
            testSettings(),
            resolveTarget = { summaryTarget() },
            timeoutMillis = 50L,
        )
        summarizer.log = { logs += it }
        val earlier = listOf(ModelMessage(role = "user", content = "hi"))
        assertNull(summarizer.summarize(earlier, ""))

        gateway.reply = null
        assertNull(summarizer.summarize(earlier, ""))

        gateway.failure = RuntimeException("provider failed api_key=sk-supersecret123")
        assertNull(summarizer.summarize(earlier, ""))
        assertTrue(logs.isNotEmpty())
        assertTrue(logs.last().contains("[redacted]"))
        assertFalse(logs.last().contains("sk-supersecret123"))

        gateway.failure = null
        gateway.reply = "should not be returned"
        gateway.wait = CompletableDeferred()
        assertNull(summarizer.summarize(earlier, ""))
        assertTrue(logs.last().contains("timed out"))
    }

    @Test
    fun cancellationIsRethrownNotSwallowed() = runTest {
        val gateway = SummaryGateway().apply { failure = CancellationException("stop") }
        val summarizer = LlmContextSummarizer(gateway, testSettings(), resolveTarget = { summaryTarget() })
        var caught: Throwable? = null
        try {
            summarizer.summarize(listOf(ModelMessage(role = "user", content = "hi")), "")
        } catch (e: CancellationException) {
            caught = e
        }
        assertNotNull(caught)
        assertTrue(caught is CancellationException)
    }

    @Test
    fun oversizedTranscriptTruncatesMessagesAndKeepsHeadQuarterAndTailThreeQuarters() = runTest {
        val gateway = SummaryGateway()
        val summarizer = LlmContextSummarizer(gateway, testSettings(), resolveTarget = { summaryTarget() })
        val earlier = (0 until 100).map { index ->
            ModelMessage(role = "user", content = "MSG_$index " + "a".repeat(2990))
        }
        val longDigest = "DIGEST_HEAD " + "d".repeat(10_000)
        summarizer.summarize(earlier, longDigest)
        val user = gateway.calls.single().messages.contentAt(1).orEmpty()
        assertTrue("total transcript must stay bounded", user.length <= LlmContextSummarizer.MAX_TRANSCRIPT_CHARS)
        assertTrue("head kept", user.contains("MSG_0"))
        assertTrue("tail kept", user.contains("MSG_99"))
        assertTrue("middle omitted with count", user.contains("省略") && user.contains("条较早消息"))
        assertFalse("middle messages are dropped", user.contains("MSG_50"))
        assertTrue("old digest is truncated and carried", user.contains("DIGEST_HEAD"))

        val single = SummaryGateway()
        val singleSummarizer = LlmContextSummarizer(single, testSettings(), resolveTarget = { summaryTarget() })
        singleSummarizer.summarize(
            listOf(ModelMessage(role = "user", content = "HEAD " + "x".repeat(100_000) + " TAIL_MARKER")),
            "",
        )
        val singleUser = single.calls.single().messages.contentAt(1).orEmpty()
        assertFalse("single message is capped before sending", singleUser.contains("TAIL_MARKER"))
        assertTrue(singleUser.length < LlmContextSummarizer.MAX_TRANSCRIPT_CHARS)
    }

    @Test
    fun summaryOutputIsCappedWithHeadAndTail() = runTest {
        val reply = "HEADMARK " + "m".repeat(20_000) + " TAILMARK"
        val gateway = SummaryGateway(reply = reply)
        val summarizer = LlmContextSummarizer(gateway, testSettings(), resolveTarget = { summaryTarget() })
        val summary = summarizer.summarize(listOf(ModelMessage(role = "user", content = "hi")), "")
        assertNotNull(summary)
        assertTrue(summary!!.length <= LlmContextSummarizer.MAX_SUMMARY_CHARS)
        assertTrue(summary.startsWith("HEADMARK"))
        assertTrue(summary.endsWith("TAILMARK"))
        assertTrue(summary.contains("摘要已截断"))
    }
}

private fun JsonArray.toList(): List<JsonObject> = mapNotNull { it as? JsonObject }
