package app.collab.schedule

import app.collab.FakeSettingsDao
import app.collab.data.SettingsStore
import app.collab.model.ToolSpec
import app.collab.provider.ProviderCatalog
import app.collab.storage.JvmAesGcmCipher
import app.collab.storage.SecretBox
import javax.crypto.KeyGenerator
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ScheduledAgentCatalogTest {
    private fun newStore(dao: FakeSettingsDao = FakeSettingsDao()): SettingsStore = SettingsStore(
        dao,
        SecretBox(JvmAesGcmCipher(KeyGenerator.getInstance("AES").apply { init(256) }.generateKey())),
    )

    private fun ToolSpec.actionEnum(): List<String> =
        parameters.getValue("properties").jsonObject.getValue("action").jsonObject
            .getValue("enum").jsonArray.map { it.jsonPrimitive.content }

    private fun ToolSpec.requiredFields(): List<String> =
        parameters.getValue("required").jsonArray.map { it.jsonPrimitive.content }

    @Test
    fun defaultConfigIsOpencodeGoDeepseekLow() {
        val config = ScheduledAgentModelConfig.DEFAULT
        assertEquals("opencode-go", config.providerId)
        assertEquals("deepseek-v4.1-flash", config.modelId)
        assertEquals("low", config.effort)
        assertEquals("opencode-go/deepseek-v4.1-flash", config.model().key)
        assertEquals("opencode-go/deepseek-v4.1-flash", config.resolvedModel().key)
        assertEquals(ScheduledAgentModelConfig(), ScheduledAgentModelConfig.DEFAULT)
    }

    @Test
    fun saveAndLoadRoundTripsKimiMaxEffort() = runTest {
        val store = newStore()
        assertEquals(ScheduledAgentModelConfig(), store.getScheduledAgentModel())

        val config = ScheduledAgentModelConfig(
            providerId = ProviderCatalog.KIMI_CODE,
            modelId = ProviderCatalog.KIMI_MODEL,
            effort = "max",
        )
        store.saveScheduledAgentModel(config)

        assertEquals(config, store.getScheduledAgentModel())
        assertEquals(config, store.observeScheduledAgentModel().first())
    }

    @Test
    fun saveRejectsInvalidEffort() = runTest {
        val store = newStore()
        val invalid = ScheduledAgentModelConfig(
            providerId = ProviderCatalog.KIMI_CODE,
            modelId = ProviderCatalog.KIMI_MODEL,
            effort = "ultra",
        )
        val error = runCatching { store.saveScheduledAgentModel(invalid) }.exceptionOrNull()
        assertTrue(error is IllegalArgumentException)
        assertEquals(ScheduledAgentModelConfig(), store.getScheduledAgentModel())
    }

    @Test
    fun corruptStoredJsonFallsBackToDefault() = runTest {
        val store = newStore()
        store.putSetting(SettingsStore.KEY_SCHEDULED_AGENT_MODEL, "{not valid json")
        assertEquals(ScheduledAgentModelConfig(), store.getScheduledAgentModel())
        assertEquals(ScheduledAgentModelConfig(), store.observeScheduledAgentModel().first())
    }

    @Test
    fun unknownStoredModelOrEffortFallsBackToDefault() = runTest {
        val store = newStore()
        store.putSetting(
            SettingsStore.KEY_SCHEDULED_AGENT_MODEL,
            """{"providerId":"opencode-go","modelId":"missing-model","effort":"low"}""",
        )
        assertEquals(ScheduledAgentModelConfig(), store.getScheduledAgentModel())

        store.putSetting(
            SettingsStore.KEY_SCHEDULED_AGENT_MODEL,
            """{"providerId":"opencode-go","modelId":"deepseek-v4.1-flash","effort":"ultra"}""",
        )
        assertEquals(ScheduledAgentModelConfig(), store.getScheduledAgentModel())
    }

    @Test
    fun scheduledAgentGeneralToolSpecsWhitelistOnlyReadOnlyTools() {
        val specs = scheduledAgentGeneralToolSpecs()
        assertEquals(listOf("project", "agent", "memory", "web"), specs.map { it.name })

        val byName = specs.associateBy { it.name }
        assertFalse(byName.containsKey("task"))
        assertFalse(byName.containsKey("todo"))
        assertFalse(byName.containsKey("schedule"))

        assertEquals(
            listOf("list", "read", "search", "grep", "glob", "git"),
            byName.getValue("project").actionEnum(),
        )
        assertEquals(listOf("list"), byName.getValue("agent").actionEnum())
        assertEquals(listOf("read", "search"), byName.getValue("memory").actionEnum())
        assertEquals(listOf("search", "fetch"), byName.getValue("web").actionEnum())

        // Memory spec exposes no mutation actions.
        val memory = byName.getValue("memory")
        val memoryActions = memory.actionEnum()
        for (forbidden in listOf("write", "forget", "consolidate", "merge")) {
            assertFalse(memoryActions.contains(forbidden))
            assertFalse(memory.description.contains(forbidden))
        }
        // Description of every whitelisted tool avoids dropped/forbidden actions.
        assertFalse(byName.getValue("project").description.contains("write"))
    }

    @Test
    fun memoryConsolidationToolSpecIsScopedAndHasNoConsolidateAction() {
        val specs = memoryConsolidationToolSpecs()
        assertEquals(1, specs.size)
        val memory = specs.single()
        assertEquals("memory", memory.name)
        assertEquals(
            listOf("list", "search", "merge", "write", "forget"),
            memory.actionEnum(),
        )
        assertEquals(listOf("action"), memory.requiredFields())
        assertFalse(memory.actionEnum().contains("consolidate"))
        assertFalse(memory.description.contains("consolidate"))

        val props = memory.parameters.getValue("properties").jsonObject
        assertTrue(props.containsKey("scope"))
        assertTrue(props.containsKey("keys"))
        assertTrue(props.containsKey("into"))
        assertTrue(props.containsKey("value"))
        assertTrue(props.containsKey("kind"))
        assertTrue(props.containsKey("importance"))
        assertTrue(props.containsKey("query"))
        assertTrue(props.containsKey("offset"))
        assertTrue(props.containsKey("limit"))
        val kinds = props.getValue("kind").jsonObject.getValue("enum")
            .jsonArray.map { it.jsonPrimitive.content }
        assertEquals(
            listOf("fact", "decision", "preference", "constraint", "procedure", "entity"),
            kinds,
        )
        val keysSchema: JsonObject = props.getValue("keys").jsonObject
        assertEquals("50", keysSchema.getValue("maxItems").jsonPrimitive.content)
    }

    @Test
    fun promptsContainTheirMarkerTags() {
        assertTrue(SCHEDULED_AGENT_SYSTEM_PROMPT.startsWith("[SCHEDULED_TASK_AGENT]"))
        assertTrue(SCHEDULED_AGENT_SYSTEM_PROMPT.contains("SCHEDULED_TASK_AGENT"))
        assertTrue(SCHEDULED_AGENT_SYSTEM_PROMPT.contains("后台"))
        assertTrue(MEMORY_CONSOLIDATION_SYSTEM_PROMPT.startsWith("[MEMORY_CONSOLIDATION_AGENT]"))
        assertTrue(MEMORY_CONSOLIDATION_SYSTEM_PROMPT.contains("MEMORY_CONSOLIDATION_AGENT"))
        assertTrue(MEMORY_CONSOLIDATION_SYSTEM_PROMPT.contains("global"))
        assertTrue(MEMORY_CONSOLIDATION_SYSTEM_PROMPT.contains("scope"))
    }
}
