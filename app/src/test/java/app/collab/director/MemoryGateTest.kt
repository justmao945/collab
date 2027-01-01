package app.collab.director
import app.collab.FakeMemoryDao

import app.collab.FakeSettingsDao
import app.collab.data.MemoryCandidate
import app.collab.data.MemoryKinds
import app.collab.data.MemoryPutStatus
import app.collab.data.MemoryStore
import app.collab.data.SettingsStore
import app.collab.data.WordSegmenter
import app.collab.storage.JvmAesGcmCipher
import app.collab.storage.SecretBox
import javax.crypto.KeyGenerator
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

private class DictionarySegmenter(private val dictionary: List<String>) : WordSegmenter {
    override fun tokenize(text: String): List<String> {
        val lowered = text.lowercase()
        val out = ArrayList<String>()
        for (word in dictionary) {
            var index = lowered.indexOf(word)
            while (index >= 0) {
                out += word
                index = lowered.indexOf(word, index + word.length)
            }
        }
        val latin = Regex("[a-z0-9]+").findAll(lowered).map { it.value }
        for (token in latin) if (token !in out) out += token
        return out
    }
}

class MemoryGateTest {
    private fun settings(dao: FakeSettingsDao): SettingsStore = SettingsStore(
        dao,
        SecretBox(JvmAesGcmCipher(KeyGenerator.getInstance("AES").apply { init(256) }.generateKey())),
    )

    @Test
    fun writeGateRejectsSecretsControlsOversizeKindsAndRanges() = runBlocking {
        val store = MemoryStore(FakeMemoryDao(), settings(FakeSettingsDao()), { 1_000L })
        val secrets = listOf(
            "Bearer abcdef1234",
            "api_key=sk-secret-value",
            "token: abcdef",
            "password=hunter2",
            "-----BEGIN RSA PRIVATE KEY-----",
            "private key: abc",
        )
        for (secret in secrets) {
            assertTrue(
                "secret must be rejected: $secret",
                runCatching { store.write("k", secret, null) }.isFailure,
            )
        }
        assertTrue(runCatching { store.write("k", "bad\u0000value", null) }.isFailure)
        assertTrue(runCatching { store.write("k".repeat(129), "v", null) }.isFailure)
        assertTrue(runCatching { store.write("k", "x".repeat(1025), null) }.isFailure)
        assertTrue(runCatching { store.write("k", "v", null, kind = "bad") }.isFailure)
        assertTrue(runCatching { store.write("k", "v", null, importance = 0) }.isFailure)
        assertTrue(runCatching { store.write("k", "v", null, importance = 6) }.isFailure)
        assertTrue(runCatching { store.write("k", "v", null, confidence = 1.1) }.isFailure)
        assertTrue(runCatching { store.write("k", "v", null, tags = List(9) { "t$it" }) }.isFailure)
        assertTrue(runCatching { store.write("k", "v", null, tags = listOf("x".repeat(33))) }.isFailure)
        assertTrue("rejected writes must not persist", store.snapshot().global.isEmpty())
        assertEquals(MemoryKinds.ALL.size, 6)
    }

    @Test
    fun automaticMemoryRequiresImportanceFourAndValueAtMost300() = runBlocking {
        val store = MemoryStore(FakeMemoryDao(), settings(FakeSettingsDao()), { 1_000L })
        fun candidate(key: String, value: String, importance: Int) = MemoryCandidate(
            key = key,
            value = value,
            kind = "fact",
            importance = importance,
            confidence = 0.9,
            source = MemoryStore.SOURCE_AUTO,
            sourceWorkerId = "w1",
        )
        val low = store.put(candidate("low", "low auto fact", 3), null)
        assertEquals(MemoryPutStatus.REJECTED, low.status)
        val high = store.put(candidate("high", "v".repeat(300), 4), null)
        assertEquals(MemoryPutStatus.ACCEPTED, high.status)
        val tooLong = store.put(candidate("long", "v".repeat(301), 4), null)
        assertEquals(MemoryPutStatus.REJECTED, tooLong.status)
        assertTrue(
            store.write("manual-fact", "durable manual fact", null, kind = "preference").key.isNotBlank(),
        )
        assertFalse(store.snapshot().global.isEmpty())
        assertEquals(2, store.snapshot().global.size)
    }

    @Test
    fun noEntryCapKeepsAllEntriesAndSearchFindsTheTarget() = runBlocking {
        var now = 1_000L
        val store = MemoryStore(FakeMemoryDao(), settings(FakeSettingsDao()), { now++ })
        for (i in 0 until 500) store.write("g$i", "value $i", null)
        val afterGlobal = store.snapshot()
        assertEquals(500, afterGlobal.global.size)
        assertTrue(afterGlobal.global.any { it.key == "g0" })
        assertTrue(afterGlobal.global.any { it.key == "g499" })
        assertEquals("g499", store.search("key-499", null).entries.first().entry.key)
    }

    @Test
    fun retrievalUsesWordSegmenterForChineseAndEnglishAndRespectsTokenBudget() = runBlocking {
        val dictionary = DictionarySegmenter(listOf("账单", "页面", "金额", "格式化", "说明", "天气"))
        val zh = MemoryStore(FakeMemoryDao(), settings(FakeSettingsDao()), { 10_000L }, dictionary)
        zh.write("账单金额", "账单页面金额格式化说明", "p1")
        zh.write("天气", "今天天气不错", "p1")
        val zhHits = zh.search("金额格式", projectId = "p1", topK = 8, maxTokens = 600)
        assertEquals("账单金额", zhHits.entries.first().entry.key)
        assertTrue(zhHits.tokens <= 600)

        val en = MemoryStore(FakeMemoryDao(), settings(FakeSettingsDao()), { 10_000L }, WordSegmenter { text ->
            Regex("[a-z0-9]+").findAll(text.lowercase()).map { it.value }.toList()
        })
        en.write("billing", "Billing page amount formatting", "p1")
        en.write("weather", "Weather forecast tomorrow", "p1")
        val enHits = en.search("billing amount", projectId = "p1")
        assertEquals("billing", enHits.entries.first().entry.key)

        var now = 20_000L
        val big = MemoryStore(FakeMemoryDao(), settings(FakeSettingsDao()), { now++ })
        for (i in 0 until 20) {
            big.write("entry$i", "alpha " + "w".repeat(900), "p1")
        }
        val capped = big.search("alpha", projectId = "p1", maxTokens = 100)
        assertTrue("tokens=${capped.tokens}", capped.tokens <= 100)
        val injected = big.injection("p1")
        assertTrue("injection chars=${injected.length}", injected.length <= MemoryStore.MAX_INJECTION_CHARS)
        assertTrue(injected.startsWith("## Memory"))
    }

    @Test
    fun scopedMergeAndForgetAreAtomicAndCrossScopeSafe() = runBlocking {
        val now = 100_000L
        val store = MemoryStore(FakeMemoryDao(), settings(FakeSettingsDao()), { now })
        store.write("keep", "keep this", null)
        store.write("old", "old value", null)
        store.write("target", "target value", null)
        store.write("gone", "gone value", null)
        store.write("old", "project old", "proj-a")
        store.write("target", "project target", "proj-a")
        val before = store.snapshot()

        assertFalse(store.mergeInScope(null, emptyList(), "target", "x").success)
        val missing = store.mergeInScope(null, listOf("old", "missing"), "target", "x")
        assertFalse(missing.success)
        val secret = store.mergeInScope(null, listOf("old"), "target", "token=secret")
        assertFalse(secret.success)
        val badImportance = store.mergeInScope(null, listOf("old"), "target", "merged", importance = 9)
        assertFalse(badImportance.success)
        assertEquals("malformed merges change nothing", before, store.snapshot())

        val merged = store.mergeInScope(null, listOf("old"), "target", "merged value")
        assertTrue(merged.success)
        assertEquals(listOf("old"), merged.removedKeys)
        val deleted = store.forgetInScope(null, listOf("gone", "missing"))
        assertEquals(listOf("gone"), deleted)
        val after = store.snapshot()
        assertEquals("merged value", after.global.first { it.key == "target" }.value)
        assertFalse(after.global.any { it.key == "old" || it.key == "gone" })
        assertEquals("project old", after.projects.getValue("proj-a").first { it.key == "old" }.value)
        assertEquals("project target", after.projects.getValue("proj-a").first { it.key == "target" }.value)

        val projectMerge = store.mergeInScope("proj-a", listOf("old", "target"), "target", "project merged")
        assertTrue(projectMerge.success)
        assertEquals(listOf("old"), projectMerge.removedKeys)
        val finalState = store.snapshot()
        assertEquals("project merged", finalState.projects.getValue("proj-a").first { it.key == "target" }.value)
        assertFalse(finalState.projects.getValue("proj-a").any { it.key == "old" })
        assertEquals("merged value", finalState.global.first { it.key == "target" }.value)
    }
}
