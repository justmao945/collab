package app.collab.director

import app.collab.FakeMemoryDao
import app.collab.FakeSettingsDao
import app.collab.data.MemoryStore
import app.collab.data.SettingsStore
import app.collab.model.ModelCompletion
import app.collab.model.ModelDelta
import app.collab.model.ToolSpec
import app.collab.net.DirectorGateway
import app.collab.provider.ProviderCatalog
import app.collab.schedule.MEMORY_CONSOLIDATION_SYSTEM_PROMPT
import app.collab.schedule.MemoryConsolidationAgent
import app.collab.storage.JvmAesGcmCipher
import app.collab.storage.SecretBox
import javax.crypto.KeyGenerator
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

private class MemoryGateway(
    var reply: String = """{"entries":[]}""",
    private val directorReplies: ArrayDeque<ModelCompletion> = ArrayDeque(),
) : DirectorGateway {
    var replyFor: (String) -> String = { reply }
    var replyForCall: (String, String) -> String = { system, _ -> replyFor(system) }
    var extractionGate: CompletableDeferred<Unit>? = null
    val extractionStarted = CompletableDeferred<Unit>()
    var maintenanceError: Exception? = null
    val maintenanceCalls = ArrayList<Pair<String, String>>()
    val maintenanceRoutes = ArrayList<Triple<String, String, String>>()
    val directorCalls = ArrayList<JsonArray>()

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
        val user = ((messages.getOrNull(1) as? JsonObject)?.get("content") as? JsonPrimitive)?.content.orEmpty()
        if (system.contains(MEMORY_EXTRACTION_MARKER)) {
            maintenanceCalls += system to user
            maintenanceRoutes += Triple(providerId, modelId, reasoningEffort)
            maintenanceError?.let { throw it }
            extractionGate?.let { gate ->
                extractionStarted.complete(Unit)
                gate.await()
            }
            return ModelCompletion(
                content = replyForCall(system, user),
                reasoning = null,
                toolCalls = emptyList(),
                usage = null,
                finishReason = "stop",
            )
        }
        directorCalls += messages
        val completion = directorReplies.removeFirstOrNull() ?: ModelCompletion(
            content = "Done.",
            reasoning = null,
            toolCalls = emptyList(),
            usage = null,
            finishReason = "stop",
        )
        completion.content?.let { onDelta(ModelDelta(content = it)) }
        return completion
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

private class ConcurrencyProbeGateway : DirectorGateway {
    val started = CompletableDeferred<Unit>()
    val hold = CompletableDeferred<Unit>()
    val inFlight = AtomicInteger(0)
    val maxInFlight = AtomicInteger(0)
    val calls = AtomicInteger(0)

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
        val active = inFlight.incrementAndGet()
        maxInFlight.updateAndGet { current -> maxOf(current, active) }
        val index = calls.incrementAndGet()
        try {
            if (index == 1) started.complete(Unit)
            hold.await()
            return ModelCompletion(
                content = "Done.",
                reasoning = null,
                toolCalls = emptyList(),
                usage = null,
                finishReason = "stop",
            )
        } finally {
            inFlight.decrementAndGet()
        }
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

class MemoryMaintenanceTest {
    private fun settings(dao: FakeSettingsDao): SettingsStore = SettingsStore(
        dao,
        SecretBox(JvmAesGcmCipher(KeyGenerator.getInstance("AES").apply { init(256) }.generateKey())),
    )

    private fun setup(reply: String): Triple<SettingsStore, MemoryStore, MemoryGateway> {
        val storeSettings = settings(FakeSettingsDao())
        runBlocking { storeSettings.saveApiKey("test-key") }
        val gateway = MemoryGateway(reply)
        return Triple(storeSettings, MemoryStore(FakeMemoryDao(), storeSettings, { 50_000L }), gateway)
    }

    @Test
    fun extractionAppliesWriteGatesAndCapsAtEight() = runBlocking {
        val entries = (0 until 10).joinToString(",") { i ->
            when (i) {
                1 -> """{"key":"low","value":"low importance fact","kind":"fact","importance":3,"confidence":0.9}"""
                2 -> """{"key":"secret","value":"api_key=sk-secret-value","kind":"fact","importance":4,"confidence":0.9}"""
                else -> """{"key":"k$i","value":"durable fact $i","kind":"fact","importance":4,"confidence":0.9}"""
            }
        }
        val (settings, memory, gateway) = setup("""{"entries":[$entries]}""")
        val maintenance = MemoryMaintenance(settings, memory, gateway, clock = { 50_000L })
        val result = maintenance.extractFrom("  transcript content  ")
        assertEquals(MemoryExtractionResult(accepted = 6, rejected = 4), result)
        val snapshot = memory.snapshot()
        assertEquals(6, snapshot.global.size)
        assertFalse(snapshot.global.any { it.key == "low" || it.key == "secret" })
        assertEquals(MemoryStore.SOURCE_AUTO, snapshot.global.first().source)
        val call = gateway.maintenanceCalls.single()
        assertTrue(call.first.contains(MEMORY_EXTRACTION_MARKER))
        assertEquals("transcript content", call.second)
        assertEquals(
            "extraction falls back to the flash model on the keyed provider",
            Triple("kimi-code", "k3.2-flash", "low"),
            gateway.maintenanceRoutes.single(),
        )
    }

    @Test
    fun extractionSkipsBlankAndMalformedResponses() = runBlocking {
        val (settings, memory, gateway) = setup(
            """{"entries":[{"key":"fact","value":"durable fact","kind":"fact","importance":4,"confidence":0.9}]}""",
        )
        val maintenance = MemoryMaintenance(settings, memory, gateway, clock = { 50_000L })
        assertNull(maintenance.extractFrom("   "))
        assertTrue(gateway.maintenanceCalls.isEmpty())
        assertEquals(MemoryExtractionResult(accepted = 1, rejected = 0), maintenance.extractFrom("first transcript"))
        assertEquals(1, gateway.maintenanceCalls.size)
        gateway.replyFor = { "{malformed" }
        assertNull(maintenance.extractFrom("second transcript"))
        assertEquals(1, memory.snapshot().global.size)
        gateway.replyFor = { """{"entries":[{"key":"x","value":"v","kind":"fact","importance":4,"extra":true}]}""" }
        assertNull("strict JSON rejects unknown fields", maintenance.extractFrom("third transcript"))
        assertEquals(1, memory.snapshot().global.size)
    }

    @Test
    fun concurrentExtractionSkipsWhilePreviousStillRunsAndRunsAgainAfter() = runBlocking {
        val (settings, memory, gateway) = setup("""{"entries":[]}""")
        gateway.replyForCall = { _, user ->
            val key = "k-${user.hashCode()}"
            """{"entries":[{"key":"$key","value":"durable fact","kind":"fact","importance":4,"confidence":0.9}]}"""
        }
        val gate = CompletableDeferred<Unit>()
        gateway.extractionGate = gate
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            val maintenance = MemoryMaintenance(settings, memory, gateway, clock = { 50_000L })
            maintenance.extractInBackground(scope, "first transcript")
            withTimeout(5_000) { gateway.extractionStarted.await() }
            maintenance.extractInBackground(scope, "second transcript")
            delay(100)
            assertEquals("concurrent compaction is skipped", 1, gateway.maintenanceCalls.size)
            gate.complete(Unit)
            withTimeout(5_000) { while (memory.snapshot().global.isEmpty()) delay(10) }
            withTimeout(5_000) {
                while (gateway.maintenanceCalls.size < 2) {
                    maintenance.extractInBackground(scope, "third transcript")
                    delay(10)
                }
            }
            assertEquals(2, gateway.maintenanceCalls.size)
            assertTrue(gateway.maintenanceCalls[0].second.contains("first transcript"))
            assertTrue(gateway.maintenanceCalls[1].second.contains("third transcript"))
            assertFalse(gateway.maintenanceCalls.any { it.second.contains("second transcript") })
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun failedExtractionLogsRedactedAndDoesNotRetry() = runBlocking {
        val (settings, memory, gateway) = setup("""{"entries":[]}""")
        gateway.maintenanceError = RuntimeException("provider failed api_key=sk-supersecret123 token=abc")
        val logs = ArrayList<String>()
        val logged = CompletableDeferred<Unit>()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            val maintenance = MemoryMaintenance(settings, memory, gateway, clock = { 50_000L })
            maintenance.log = { message ->
                logs += message
                logged.complete(Unit)
            }
            maintenance.extractInBackground(scope, "failing transcript")
            withTimeout(5_000) { logged.await() }
            delay(100)
            assertEquals("failure is not retried", 1, gateway.maintenanceCalls.size)
            assertEquals(1, logs.size)
            assertTrue(logs.single().contains("memory extraction failed"))
            assertTrue(logs.single().contains("[redacted]"))
            assertFalse(logs.single().contains("sk-supersecret123"))
            assertTrue(memory.snapshot().global.isEmpty())
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun extractionSkipsWhenNoProviderKeyIsSaved() = runBlocking {
        val storeSettings = settings(FakeSettingsDao())
        val memory = MemoryStore(FakeMemoryDao(), storeSettings, { 50_000L })
        val gateway = MemoryGateway("""{"entries":[]}""")
        val maintenance = MemoryMaintenance(storeSettings, memory, gateway, clock = { 50_000L })
        assertNull(maintenance.extractFrom("transcript without keys"))
        assertTrue(gateway.maintenanceCalls.isEmpty())
    }

    @Test
    fun scheduledAndManualConsolidationSerializeOnSharedGate() = runBlocking {
        val storeSettings = settings(FakeSettingsDao())
        storeSettings.saveApiKey("oc-key", ProviderCatalog.OPENCODE_GO)
        val memory = MemoryStore(FakeMemoryDao(), storeSettings, { 100_000L })
        memory.write("fact", "durable fact", null)
        val gateway = ConcurrencyProbeGateway()
        val agent = MemoryConsolidationAgent(storeSettings, memory, gateway, clock = { 100_000L })
        val maintenance = MemoryMaintenance(
            storeSettings,
            memory,
            gateway,
            { 100_000L },
            consolidationAgent = agent,
        )
        coroutineScope {
            val scheduled = async(Dispatchers.Default) { agent.consolidate() }
            withTimeout(5_000) { gateway.started.await() }
            val manual = async(Dispatchers.Default) { maintenance.consolidate() }
            delay(150)
            assertEquals("second consolidation must wait for the shared gate", 1, gateway.calls.get())
            assertEquals(1, gateway.maxInFlight.get())
            assertFalse("manual consolidation waits while scheduled runs", manual.isCompleted)
            gateway.hold.complete(Unit)
            val scheduledResult = withTimeout(5_000) { scheduled.await() }
            val manualResult = withTimeout(5_000) { manual.await() }
            assertEquals(2, gateway.calls.get())
            assertEquals("model calls never overlap", 1, gateway.maxInFlight.get())
            assertFalse(scheduledResult.success)
            assertFalse(manualResult.success)
        }
    }

    @Test
    fun consolidationDelegatesToSharedAgent() = runBlocking {
        val storeSettings = settings(FakeSettingsDao())
        runBlocking { storeSettings.saveApiKey("test-key") }
        val memory = MemoryStore(FakeMemoryDao(), storeSettings, { 100_000L })
        val gateway = MemoryGateway()
        val shared = MemoryConsolidationAgent(storeSettings, memory, gateway, { 100_000L })
        val maintenance = MemoryMaintenance(storeSettings, memory, gateway, { 100_000L }, shared)

        val emptyOutcome = maintenance.consolidate()
        assertTrue(emptyOutcome.success)
        assertEquals("暂无记忆需要整理", emptyOutcome.report)
        assertEquals(0, emptyOutcome.toolCalls)
        assertTrue("empty consolidation makes no LLM call", gateway.directorCalls.isEmpty())

        memory.write("target", "target value", null)
        val honestOutcome = maintenance.consolidate()
        assertFalse("a model reply with zero tool calls is not success", honestOutcome.success)
        assertEquals(0, honestOutcome.toolCalls)
        assertTrue(honestOutcome.report.contains("未调用"))
        val consolidationCall = gateway.directorCalls.single()
        val system = ((consolidationCall.first() as? JsonObject)?.get("content") as? JsonPrimitive)
            ?.content.orEmpty()
        assertTrue(system.contains(MEMORY_CONSOLIDATION_SYSTEM_PROMPT))
        assertNotNull(shared)
    }
}
