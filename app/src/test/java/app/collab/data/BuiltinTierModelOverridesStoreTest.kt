package app.collab.data

import app.collab.FakeSettingsDao
import app.collab.model.ChildTierModelOverride
import app.collab.storage.JvmAesGcmCipher
import app.collab.storage.SecretBox
import javax.crypto.KeyGenerator
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class BuiltinTierModelOverridesStoreTest {
    private fun newStore(dao: FakeSettingsDao = FakeSettingsDao()): SettingsStore = SettingsStore(
        dao,
        SecretBox(JvmAesGcmCipher(KeyGenerator.getInstance("AES").apply { init(256) }.generateKey())),
    )

    @Test
    fun saveLoadObserveAndClearRoundTrip() = runTest {
        val store = newStore()
        assertTrue(store.getBuiltinTierModelOverrides().isEmpty())
        assertTrue(store.observeBuiltinTierModelOverrides().first().isEmpty())

        val small = ChildTierModelOverride("k3.1-pro", "max")
        store.saveBuiltinTierModelOverride("small", small)
        assertEquals(small, store.getBuiltinTierModelOverride("small"))
        assertEquals(mapOf("small" to small), store.observeBuiltinTierModelOverrides().first())

        val good = ChildTierModelOverride("k3.2-flash", "low")
        store.saveBuiltinTierModelOverride("good", good)
        assertEquals(
            mapOf("small" to small, "good" to good),
            store.getBuiltinTierModelOverrides(),
        )

        store.saveBuiltinTierModelOverride("small", null)
        assertNull(store.getBuiltinTierModelOverride("small"))
        assertEquals(mapOf("good" to good), store.getBuiltinTierModelOverrides())

        store.saveBuiltinTierModelOverride("good", null)
        assertTrue(store.getBuiltinTierModelOverrides().isEmpty())
        assertTrue(store.observeBuiltinTierModelOverrides().first().isEmpty())
    }

    @Test
    fun invalidTierModelAndEffortAreRejectedWithoutChangingStorage() = runTest {
        val store = newStore()
        val valid = ChildTierModelOverride("k3.1-pro", "max")
        store.saveBuiltinTierModelOverride("small", valid)

        val badTier = runCatching {
            store.saveBuiltinTierModelOverride("huge", valid)
        }.exceptionOrNull()
        assertTrue(badTier is IllegalArgumentException)

        val badModel = runCatching {
            store.saveBuiltinTierModelOverride(
                "small",
                ChildTierModelOverride("missing-model", "low"),
            )
        }.exceptionOrNull()
        assertTrue(badModel is IllegalArgumentException)

        val badEffort = runCatching {
            store.saveBuiltinTierModelOverride(
                "small",
                ChildTierModelOverride("k3.1-pro", "ultra"),
            )
        }.exceptionOrNull()
        assertTrue(badEffort is IllegalArgumentException)

        assertEquals(mapOf("small" to valid), store.getBuiltinTierModelOverrides())
        assertNull(store.getBuiltinTierModelOverride("huge"))
    }

    @Test
    fun corruptStoredJsonDecodesToEmptyAndCanBeOverwritten() = runTest {
        val store = newStore()
        store.putSetting(SettingsStore.KEY_BUILTIN_TIER_MODEL_OVERRIDES, "{broken")
        assertTrue(store.getBuiltinTierModelOverrides().isEmpty())
        assertTrue(store.observeBuiltinTierModelOverrides().first().isEmpty())

        val override = ChildTierModelOverride("deepseek-v4.1-flash", "high")
        store.saveBuiltinTierModelOverride("slow", override)
        assertEquals(mapOf("slow" to override), store.getBuiltinTierModelOverrides())
    }
}
