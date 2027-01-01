package app.collab.director

import app.collab.FakeMemoryDao
import app.collab.FakeSettingsDao
import app.collab.data.MemoryStore
import app.collab.data.SettingsStore
import app.collab.model.ModelCompletion
import app.collab.model.ModelDelta
import app.collab.model.ToolSpec
import app.collab.net.DirectorGateway
import app.collab.net.NodeJson
import app.collab.storage.JvmAesGcmCipher
import app.collab.storage.SecretBox
import javax.crypto.KeyGenerator
import kotlinx.coroutines.CompletableDeferred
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
        val isMaintenance = system.contains(MEMORY_EXTRACTION_MARKER) ||
            system.contains(MEMORY_CONSOLIDATION_MARKER)
        if (isMaintenance) {
            maintenanceCalls += system to user
            maintenanceError?.let { throw it }
            if (system.contains(MEMORY_EXTRACTION_MARKER)) {
                extractionGate?.let { gate ->
                    extractionStarted.complete(Unit)
                    gate.await()
                }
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
        val maintenance = MemoryMaintenance(settings, memory, gateway) { 50_000L }
        val result = maintenance.extractFrom("  transcript content  ")
        assertEquals(MemoryExtractionResult(accepted = 6, rejected = 4), result)
        val snapshot = memory.snapshot()
        assertEquals(6, snapshot.global.size)
        assertFalse(snapshot.global.any { it.key == "low" || it.key == "secret" })
        assertEquals(MemoryStore.SOURCE_AUTO, snapshot.global.first().source)
        val call = gateway.maintenanceCalls.single()
        assertTrue(call.first.contains(MEMORY_EXTRACTION_MARKER))
        assertEquals("transcript content", call.second)
    }

    @Test
    fun extractionSkipsBlankAndMalformedResponses() = runBlocking {
        val (settings, memory, gateway) = setup(
            """{"entries":[{"key":"fact","value":"durable fact","kind":"fact","importance":4,"confidence":0.9}]}""",
        )
        val maintenance = MemoryMaintenance(settings, memory, gateway) { 50_000L }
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
            val maintenance = MemoryMaintenance(settings, memory, gateway) { 50_000L }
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
            val maintenance = MemoryMaintenance(settings, memory, gateway) { 50_000L }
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
    fun consolidationAppliesPlanReturnsCountsAndRejectsMalformed() = runBlocking {
        val storeSettings = settings(FakeSettingsDao())
        runBlocking { storeSettings.saveApiKey("test-key") }
        val memory = MemoryStore(FakeMemoryDao(), storeSettings, { 100_000L })
        memory.write("keep", "keep this", null)
        memory.write("old", "old value", null)
        memory.write("target", "target value", null)
        memory.write("gone", "gone value", null)
        val gateway = MemoryGateway(
            """{"keep":["keep"],"merge":[{"into":"target","from":["old"],"value":"merged value"}],""" +
                """"drop":["gone"],"update":[{"key":"keep","importance":5}]}""",
        )
        val maintenance = MemoryMaintenance(storeSettings, memory, gateway) { 100_000L }
        val outcome = maintenance.consolidate(100_000L)
        assertTrue(outcome.success)
        assertEquals(ConsolidationCounts(kept = 1, merged = 1, dropped = 1, updated = 1), outcome.counts)
        val after = memory.snapshot()
        assertEquals("merged value", after.global.first { it.key == "target" }.value)
        assertEquals(5, after.global.first { it.key == "keep" }.importance)
        assertFalse(after.global.any { it.key == "old" || it.key == "gone" })
        assertEquals(1, gateway.maintenanceCalls.size)
        assertTrue(gateway.maintenanceCalls.single().first.contains(MEMORY_CONSOLIDATION_MARKER))

        gateway.replyFor = { """{"drop":["missing"]}""" }
        val failed = maintenance.consolidate(200_000L)
        assertFalse(failed.success)
        assertNotNull(failed.error)
        assertEquals("malformed plan changes nothing", after, memory.snapshot())

        gateway.replyFor = { """{"keep":[],"merge":[],"drop":["target"],"update":[]}""" }
        val dropped = maintenance.consolidate(200_000L)
        assertTrue(dropped.success)
        assertEquals(ConsolidationCounts(dropped = 1), dropped.counts)
        assertFalse(memory.snapshot().global.any { it.key == "target" })

        val emptyMemory = MemoryStore(FakeMemoryDao(), storeSettings, { 100_000L })
        val emptyGateway = MemoryGateway()
        val emptyMaintenance = MemoryMaintenance(storeSettings, emptyMemory, emptyGateway) { 100_000L }
        val emptyOutcome = emptyMaintenance.consolidate(100_000L)
        assertTrue(emptyOutcome.success)
        assertEquals(ConsolidationCounts(), emptyOutcome.counts)
        assertTrue("empty consolidation makes no LLM call", emptyGateway.maintenanceCalls.isEmpty())
    }

    @Test
    fun consolidationProcessesLargeStoresInBoundedChunks() = runBlocking {
        val storeSettings = settings(FakeSettingsDao())
        runBlocking { storeSettings.saveApiKey("test-key") }
        val memory = MemoryStore(FakeMemoryDao(), storeSettings, { 100_000L })
        for (i in 0 until MemoryMaintenance.MAX_CONSOLIDATION_BATCH + 1) {
            memory.write("key-$i", "value $i", null)
        }
        val gateway = MemoryGateway("""{"keep":[],"merge":[],"drop":[],"update":[]}""")
        val maintenance = MemoryMaintenance(storeSettings, memory, gateway) { 100_000L }
        val outcome = maintenance.consolidate(100_000L)
        assertTrue(outcome.success)
        assertEquals(2, gateway.maintenanceCalls.size)
        val counts = gateway.maintenanceCalls.map { call ->
            NodeJson.parseToJsonElement(call.second).jsonObject["entries"]!!.jsonArray.size
        }
        assertEquals(listOf(MemoryMaintenance.MAX_CONSOLIDATION_BATCH, 1), counts)
    }
}
