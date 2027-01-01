package app.collab.data

import app.collab.FakeSettingsDao
import app.collab.db.SettingEntity
import app.collab.director.DirectorPrompt
import app.collab.director.directorToolSpecs
import app.collab.model.AgentSettings
import app.collab.model.DEFAULT_AGENT_PROMPT
import app.collab.model.DEFAULT_EFFORT
import app.collab.model.ToolSpec
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import app.collab.provider.ModelCatalog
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
    fun builtInBehaviorPromptDeclaresDelegationSafetyAndOwnershipPolicy() {
        val prompt = DEFAULT_AGENT_PROMPT
        // Delegation is the default for substantial implementation and broad exploration.
        assertTrue(prompt.contains("substantial implementation"))
        assertTrue(prompt.contains("multi-file"))
        assertTrue(prompt.contains("architecture"))
        assertTrue(prompt.contains("exploratory reads"))
        assertTrue(prompt.contains("do not duplicate"))
        assertTrue(prompt.contains("parallel"))
        // Direct reads are limited to trivial bounded lookups and targeted verification.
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
        // Honest capability statement, Node-vs-local boundary and no invented claims.
        assertTrue(prompt.contains("no shell"))
        assertTrue(prompt.contains("paired Agent Node runs child agents"))
        assertTrue(prompt.contains("provider API keys stay on this device"))
        assertTrue(prompt.contains("never request or expose secrets"))
        assertFalse(prompt.contains("delegate_task"))
        assertFalse(prompt.contains("project_read"))
        assertFalse(prompt.contains("worker_profile_list"))
        assertFalse(prompt.contains("200 lines"))
        assertFalse(prompt.lowercase().contains("persistent session"))
        assertFalse(prompt.contains("profileId"))
        // Multi-node tier-based delegation targets and selection policy are part of the prompt.
        assertTrue(prompt.contains("nodeId + projectId + tier"))
        assertTrue(prompt.contains("good by default"))
        assertTrue(prompt.contains("small only for trivial single-step mechanical or lookup subtasks"))
        assertTrue(prompt.contains("slow only for architecture, design, plan or diff review"))
        assertTrue(prompt.contains("executor the user selected"))
        assertTrue(prompt.contains("agent tool"))
        assertTrue(prompt.contains("project tool"))
        assertTrue(prompt.contains("Pass nodeId when the user named a node"))
        assertTrue(prompt.contains("the app asks the user to choose the node"))
    }

    @Test
    fun wirePromptAppendsManifestFromCurrentRegisteredToolSpecs() {
        val specs = directorToolSpecs()
        val system = DirectorPrompt.systemPrompt(specs)
        assertTrue(system.startsWith(DEFAULT_AGENT_PROMPT))
        assertTrue(system.contains("<available_tools total=\"${specs.size}\">"))
        for (spec in specs) {
            assertTrue("manifest must include current tool ${spec.name}", system.contains("- ${spec.name}: "))
        }
        assertTrue(system.contains("- agent: "))
        assertTrue(system.contains("- project: "))
        assertTrue(system.contains("- task: "))
        val taskSpec = specs.first { it.name == "task" }
        val taskProps = taskSpec.parameters["properties"]!!.jsonObject
        assertTrue(taskProps.containsKey("nodeId"))
        assertTrue(taskProps.containsKey("tier"))
        assertFalse(taskProps.containsKey("profileId"))
        assertEquals(
            listOf("small", "good", "slow"),
            taskProps["tier"]!!.jsonObject["enum"]!!.jsonArray.map { it.jsonPrimitive.content },
        )
        assertEquals(
            setOf("action"),
            taskSpec.parameters["required"]!!.jsonArray.map { it.jsonPrimitive.content }.toSet(),
        )
        val projectSpec = specs.first { it.name == "project" }
        assertTrue(projectSpec.parameters["properties"]!!.jsonObject.containsKey("nodeId"))
        assertFalse(system.contains("worker_profile_list"))
        assertFalse(system.contains("delegate_task"))

        val dynamic = DirectorPrompt.systemPrompt(
            listOf(ToolSpec("renamed_tool", "Does the new thing", JsonObject(emptyMap()))),
        )
        assertTrue(dynamic.contains("<available_tools total=\"1\">"))
        assertTrue(dynamic.contains("- renamed_tool: Does the new thing"))
        assertFalse(dynamic.contains("- task: "))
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
    fun kimiK32FlashSettingsRoundTripKeepsHighDefaultAndExplicitOverride() = runTest {
        val dao = FakeSettingsDao()
        val store = newStore(dao)
        val flash = ModelCatalog.require(ProviderCatalog.KIMI_CODE, ProviderCatalog.KIMI_FLASH_MODEL)

        store.saveAgentSettings(
            AgentSettings(
                providerId = ProviderCatalog.KIMI_CODE,
                modelId = ProviderCatalog.KIMI_FLASH_MODEL,
            ),
        )
        val saved = store.getAgentSettings()
        assertEquals(ProviderCatalog.KIMI_CODE, saved.providerId)
        assertEquals(ProviderCatalog.KIMI_FLASH_MODEL, saved.modelId)
        assertEquals("high", saved.effort)
        assertEquals(flash.contextWindowTokens / 2, saved.thresholdTokens)
        assertEquals("high", dao.get(SettingsStore.KEY_AGENT_EFFORT))

        // A stored model without an effort row resolves to the model default high, never max.
        dao.delete(SettingsStore.KEY_AGENT_EFFORT)
        assertEquals("high", store.getAgentSettings().effort)

        // The user may still choose another effort explicitly for K3.2 Flash.
        store.saveAgentSettings(
            AgentSettings(
                providerId = ProviderCatalog.KIMI_CODE,
                modelId = ProviderCatalog.KIMI_FLASH_MODEL,
                effort = "max",
            ),
        )
        assertEquals("max", store.getAgentSettings().effort)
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
