package app.collab.data

import app.collab.FakeSettingsDao
import app.collab.storage.JvmAesGcmCipher
import app.collab.storage.SecretBox
import javax.crypto.KeyGenerator
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class WorkerBriefStoreTest {
    private fun store(): Pair<SettingsStore, WorkerBriefStore> {
        val cipher = JvmAesGcmCipher(
            KeyGenerator.getInstance("AES").apply { init(256) }.generateKey(),
        )
        val settings = SettingsStore(FakeSettingsDao(), SecretBox(cipher))
        return settings to WorkerBriefStore(settings)
    }

    @Test
    fun putStoresRoundTripsAndRemovesBriefsInSettingsKv() = runTest {
        val (settings, briefs) = store()
        assertNull(briefs.get("w1"))
        briefs.put("w1", "  Build the settings screen  ")
        briefs.put("w2", "Review the chat timeline")
        assertEquals("Build the settings screen", briefs.get("w1"))
        assertEquals("Review the chat timeline", briefs.get("w2"))
        assertEquals(
            mapOf("w1" to "Build the settings screen", "w2" to "Review the chat timeline"),
            settings.observeSetting(WorkerBriefStore.KEY).first()?.let { WorkerBriefStore.decode(it) },
        )
        assertEquals(2, briefs.observe().first().size)
        briefs.remove("w1")
        assertNull(briefs.get("w1"))
        assertEquals(mapOf("w2" to "Review the chat timeline"), briefs.observe().first())
    }

    @Test
    fun putCapsBriefLengthAndRetainsNewestFiftyEntries() = runTest {
        val (_, briefs) = store()
        val longBrief = "x".repeat(9_500)
        briefs.put("long", longBrief)
        assertEquals(WorkerBriefStore.MAX_BRIEF_CHARS, briefs.get("long")?.length)

        for (index in 0 until 55) briefs.put("w$index", "brief $index")
        val stored = briefs.observe().first()
        assertEquals(WorkerBriefStore.MAX_ENTRIES, stored.size)
        assertNull(stored["long"])
        assertNull(stored["w0"])
        assertNull(stored["w4"])
        assertEquals("brief 5", stored["w5"])
        assertEquals("brief 54", stored["w54"])

        // Re-putting an existing worker moves it to the newest position without duplicating.
        briefs.put("w5", "updated")
        val again = briefs.observe().first()
        assertEquals(WorkerBriefStore.MAX_ENTRIES, again.size)
        assertEquals("updated", again["w5"])
        assertEquals("updated", again.values.last())
    }

    @Test
    fun blankInputsAreIgnoredAndCorruptStoredJsonSurfaces() = runTest {
        val (settings, briefs) = store()
        briefs.put("w1", "   ")
        briefs.put("", "brief")
        assertNull(briefs.get("w1"))
        assertEquals(emptyMap<String, String>(), WorkerBriefStore.decode(null))
        for (corrupt in listOf("{not-json", "", """{"a":123}""", """{"w1":"ok","":"bad"}""", """{"w1":"  "}""")) {
            assertTrue(corrupt, runCatching { WorkerBriefStore.decode(corrupt) }.isFailure)
        }
        settings.putSetting(WorkerBriefStore.KEY, "{not-json")
        assertTrue("corrupt stored briefs surface instead of falling back", runCatching { briefs.get("w1") }.isFailure)
    }
}
