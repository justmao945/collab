package app.collab.data

import app.collab.FakeSettingsDao
import app.collab.db.SettingEntity
import app.collab.model.AgentSettings
import app.collab.model.DEFAULT_AGENT_PROMPT
import app.collab.model.DEFAULT_EFFORT
import app.collab.provider.ProviderCatalog
import app.collab.storage.JvmAesGcmCipher
import app.collab.storage.SecretBox
import javax.crypto.KeyGenerator
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class SettingsPromptTest {
    private fun newStore(dao: FakeSettingsDao) = SettingsStore(
        dao,
        SecretBox(JvmAesGcmCipher(KeyGenerator.getInstance("AES").apply { init(256) }.generateKey())),
    )

    @Test
    fun builtInPromptDeclaresExplorationDelegationPolicy() {
        val prompt = DEFAULT_AGENT_PROMPT
        // Delegation is the default for substantial implementation and broad exploration.
        assertTrue(prompt.contains("delegate_task"))
        assertTrue(prompt.contains("substantial implementation"))
        assertTrue(prompt.contains("multi-file"))
        assertTrue(prompt.contains("architecture"))
        assertTrue(prompt.contains("exploratory reads"))
        assertTrue(prompt.contains("do not duplicate"))
        assertTrue(prompt.contains("parallel"))
        // Direct reads are limited to trivial bounded lookups and targeted verification.
        assertTrue(prompt.contains("project_read"))
        assertTrue(prompt.contains("trivial bounded lookups"))
        assertTrue(prompt.contains("targeted verification"))
        // Self-contained briefs and exploration-only briefs.
        assertTrue(prompt.contains("self-contained"))
        assertTrue(prompt.contains("acceptance criteria"))
        assertTrue(prompt.contains("required evidence"))
        assertTrue(prompt.contains("forbid edits"))
        // Director duties while workers run and after they finish.
        assertTrue(prompt.contains("steer"))
        assertTrue(prompt.contains("non-overlapping work"))
        assertTrue(prompt.contains("duplicate workers"))
        assertTrue(prompt.contains("final synthesis"))
        // Honest capability statement and no invented limits or session claims.
        assertTrue(prompt.contains("no shell"))
        assertFalse(prompt.contains("200 lines"))
        assertFalse(prompt.lowercase().contains("persistent session"))
        assertFalse(prompt.lowercase().contains("omp"))
    }

    @Test
    fun selectedProviderModelAndPerProviderKeysStayIndependent() = runTest {
        val dao = FakeSettingsDao()
        val store = newStore(dao)

        store.saveAgentSettings(
            AgentSettings(
                providerId = ProviderCatalog.OPENCODE_GO,
                modelId = ProviderCatalog.OPENCODE_GO_MODEL,
                effort = "high",
                contextThresholdPercent = 60,
            ),
        )
        val settings = store.getAgentSettings()
        assertEquals(ProviderCatalog.OPENCODE_GO, settings.providerId)
        assertEquals(ProviderCatalog.OPENCODE_GO_MODEL, settings.modelId)
        assertEquals("high", settings.effort)
        assertEquals(60, settings.contextThresholdPercent)

        store.saveApiKey("kimi-secret")
        store.saveApiKey("opencode-secret", ProviderCatalog.OPENCODE_GO)
        assertEquals("kimi-secret", store.readApiKey())
        assertEquals("opencode-secret", store.readApiKey(ProviderCatalog.OPENCODE_GO))
        assertTrue(dao.get(SettingsStore.KEY_KIMI_API_KEY) != "kimi-secret")
        assertTrue(dao.get(SettingsStore.KEY_OPENCODE_GO_API_KEY) != "opencode-secret")
        val presence = store.observeProviderKeyPresence().first()
        assertEquals(
            mapOf(
                ProviderCatalog.KIMI_CODE to true,
                ProviderCatalog.OPENCODE_GO to true,
            ),
            presence,
        )

        store.clearApiKey(ProviderCatalog.OPENCODE_GO)
        assertNull(store.readApiKey(ProviderCatalog.OPENCODE_GO))
        assertFalse(store.hasApiKey(ProviderCatalog.OPENCODE_GO))
        assertEquals("kimi-secret", store.readApiKey(ProviderCatalog.KIMI_CODE))
    }

    @Test
    fun savingEffortOrThresholdLeavesTheBuiltInPromptEffective() = runTest {
        val dao = FakeSettingsDao()
        val store = newStore(dao)

        assertEquals(DEFAULT_AGENT_PROMPT, store.getAgentSettings().prompt)

        // The Settings screen saves effort and threshold only; no agent_prompt row is written, so
        // updating DEFAULT_AGENT_PROMPT always reaches the Director Engine.
        store.saveAgentSettings(
            AgentSettings(
                effort = "high",
                contextThresholdPercent = 70,
            ),
        )

        assertNull(dao.get(SettingsStore.KEY_AGENT_PROMPT))
        val settings = store.getAgentSettings()
        assertEquals(DEFAULT_AGENT_PROMPT, settings.prompt)
        assertEquals("high", settings.effort)
        assertEquals(70, settings.contextThresholdPercent)
    }

    @Test
    fun storedCustomPromptIsIgnoredAndSavesNeverWriteAgentPrompt() = runTest {
        val dao = FakeSettingsDao()
        val store = newStore(dao)

        // A stale custom prompt row from an older build must never reach the Director Engine.
        dao.put(SettingEntity(SettingsStore.KEY_AGENT_PROMPT, "Custom Director prompt"))
        assertEquals(DEFAULT_AGENT_PROMPT, store.getAgentSettings().prompt)

        // Saving settings leaves the stale row untouched and writes no new agent_prompt value.
        store.saveAgentSettings(
            AgentSettings(
                prompt = "Another custom prompt",
                effort = "high",
                contextThresholdPercent = 65,
            ),
        )
        assertEquals("Custom Director prompt", dao.get(SettingsStore.KEY_AGENT_PROMPT))
        val settings = store.getAgentSettings()
        assertEquals(DEFAULT_AGENT_PROMPT, settings.prompt)
        assertEquals("high", settings.effort)
        assertEquals(65, settings.contextThresholdPercent)

        // A clean database never receives an agent_prompt row at all.
        val cleanDao = FakeSettingsDao()
        val cleanStore = newStore(cleanDao)
        cleanStore.saveAgentSettings(
            AgentSettings(
                prompt = "Custom Director prompt",
                effort = DEFAULT_EFFORT,
                contextThresholdPercent = 50,
            ),
        )
        assertNull(cleanDao.get(SettingsStore.KEY_AGENT_PROMPT))
        assertEquals(DEFAULT_AGENT_PROMPT, cleanStore.getAgentSettings().prompt)
    }
}
