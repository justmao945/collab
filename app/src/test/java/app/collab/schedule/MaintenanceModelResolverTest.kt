package app.collab.schedule

import app.collab.provider.ProviderCatalog
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class MaintenanceModelResolverTest {
    private fun resolver(
        config: ScheduledAgentModelConfig,
        keys: Map<String, String?>,
    ): MaintenanceModelResolver = MaintenanceModelResolver(
        readApiKey = { providerId -> keys[providerId] },
        readConfig = { config },
    )

    @Test
    fun usesConfiguredModelWhenItsProviderKeyExists() = runBlocking {
        val target = resolver(
            ScheduledAgentModelConfig(
                providerId = ProviderCatalog.KIMI_CODE,
                modelId = ProviderCatalog.KIMI_MODEL,
                effort = "high",
            ),
            mapOf(
                ProviderCatalog.KIMI_CODE to "kimi-key",
                ProviderCatalog.OPENCODE_GO to "oc-key",
            ),
        ).resolve()
        assertEquals("kimi-code", target!!.provider.id)
        assertEquals("k3.1-pro", target.model.modelId)
        assertEquals("kimi-key", target.apiKey)
        assertEquals("high", target.effort)
        assertEquals("Kimi K3.1 Pro", target.modelLabel)
    }

    @Test
    fun fallsBackToOtherProviderFlashWithLowWhenConfiguredProviderKeyMissing() = runBlocking {
        val opencodeConfigured = resolver(
            ScheduledAgentModelConfig.DEFAULT,
            mapOf(ProviderCatalog.KIMI_CODE to "kimi-key", ProviderCatalog.OPENCODE_GO to null),
        ).resolve()
        assertEquals("kimi-code", opencodeConfigured!!.provider.id)
        assertEquals("k3.2-flash", opencodeConfigured.model.modelId)
        assertEquals("low", opencodeConfigured.effort)
        assertEquals("kimi-key", opencodeConfigured.apiKey)

        val kimiConfigured = resolver(
            ScheduledAgentModelConfig(
                providerId = ProviderCatalog.KIMI_CODE,
                modelId = ProviderCatalog.KIMI_MODEL,
                effort = "max",
            ),
            mapOf(ProviderCatalog.KIMI_CODE to "  ", ProviderCatalog.OPENCODE_GO to "oc-key"),
        ).resolve()
        assertEquals("opencode-go", kimiConfigured!!.provider.id)
        assertEquals("deepseek-v4.1-flash", kimiConfigured.model.modelId)
        assertEquals("low", kimiConfigured.effort)
        assertEquals("oc-key", kimiConfigured.apiKey)
    }

    @Test
    fun usesConfiguredProviderFlashWhenConfiguredModelIsUnknownAndKeyExists() = runBlocking {
        val target = resolver(
            ScheduledAgentModelConfig(
                providerId = ProviderCatalog.OPENCODE_GO,
                modelId = "unknown-model",
                effort = "high",
            ),
            mapOf(ProviderCatalog.OPENCODE_GO to "oc-key", ProviderCatalog.KIMI_CODE to "kimi-key"),
        ).resolve()
        assertEquals("opencode-go", target!!.provider.id)
        assertEquals("deepseek-v4.1-flash", target.model.modelId)
        assertEquals("low", target.effort)
    }

    @Test
    fun returnsNullWhenNoProviderHasAKey() = runBlocking {
        assertNull(
            resolver(
                ScheduledAgentModelConfig.DEFAULT,
                mapOf(ProviderCatalog.KIMI_CODE to null, ProviderCatalog.OPENCODE_GO to "  "),
            ).resolve(),
        )
    }
}
