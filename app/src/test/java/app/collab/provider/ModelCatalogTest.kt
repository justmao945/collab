package app.collab.provider

import app.collab.model.AgentSettings
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ModelCatalogTest {
    @Test
    fun kimiK32FlashIsCatalogedWithHighDefaultAndMillionTokenContext() {
        val model = ModelCatalog.require(ProviderCatalog.KIMI_CODE, ProviderCatalog.KIMI_FLASH_MODEL)
        assertEquals("k3.2-flash", model.modelId)
        assertEquals("Kimi K3.2 Flash", model.name)
        assertEquals(listOf("low", "high", "max"), model.efforts)
        assertEquals("high", model.defaultEffort)
        assertEquals(1_048_576L, model.contextWindowTokens)
        assertTrue(ModelCatalog.modelsFor(ProviderCatalog.KIMI_CODE).any { it.modelId == "k3.2-flash" })

        // Same allowed Kimi Code wire compat as K3.1 Pro.
        val provider = ProviderCatalog.require(ProviderCatalog.KIMI_CODE)
        assertEquals(ProviderSpec(ProviderCatalog.KIMI_CODE, "Kimi Code", ProviderCatalog.KIMI_CHAT_ENDPOINT, ProviderCatalog.KIMI_USAGE_ENDPOINT, provider.keyUrl, true, null, true, null, ProviderCatalog.USER_AGENT, ProviderWebBackend.KIMI_CODE), provider)
        assertNull(provider.emptyToolCallContent)
        assertTrue(provider.replayReasoning)
    }

    @Test
    fun resolveKimiK32FlashYieldsHighDefaultEffort() {
        val model = ModelCatalog.resolve(ProviderCatalog.KIMI_CODE, ProviderCatalog.KIMI_FLASH_MODEL)
        assertEquals(ProviderCatalog.KIMI_FLASH_MODEL, model.modelId)
        assertEquals("high", model.defaultEffort)
        assertEquals("high", AgentSettings(modelId = ProviderCatalog.KIMI_FLASH_MODEL).effort)
        assertEquals("high", ModelCatalog.normalizeEffort(model, null))
        assertEquals("high", ModelCatalog.normalizeEffort(model, "bogus"))
        assertEquals("max", ModelCatalog.normalizeEffort(model, "max"))
    }

    @Test
    fun thresholdTokensUseK32FlashContextWindow() {
        val settings = AgentSettings(
            modelId = ProviderCatalog.KIMI_FLASH_MODEL,
            contextThresholdPercent = 50,
        )
        assertEquals(1_048_576L, settings.model.contextWindowTokens)
        assertEquals(524_288L, settings.thresholdTokens)
        assertEquals(
            1_048_576L * 80 / 100,
            settings.copy(contextThresholdPercent = 80).thresholdTokens,
        )
    }

    @Test
    fun ompProviderResolvesForReadOnlyChildAgentSummary() {
        val omp = ProviderCatalog.require(ProviderCatalog.OMP)
        assertEquals("omp", omp.id)
        assertEquals("omp", omp.name)
        assertEquals(omp, ProviderCatalog.find(ProviderCatalog.OMP))
        assertEquals(omp, ProviderCatalog.resolve(ProviderCatalog.OMP))
        // Display-only: never part of the local Director provider or key-presence lists.
        assertTrue(ProviderCatalog.providers.none { it.id == ProviderCatalog.OMP })
    }

    @Test
    fun switchingFromK31ProMaxToK32FlashLandsOnHigh() {
        val pro = ModelCatalog.require(ProviderCatalog.KIMI_CODE, ProviderCatalog.KIMI_MODEL)
        val flash = ModelCatalog.require(ProviderCatalog.KIMI_CODE, ProviderCatalog.KIMI_FLASH_MODEL)
        assertEquals("max", pro.defaultEffort)
        assertEquals("high", ModelCatalog.effortForModelPick(flash, pro.defaultEffort))
        assertEquals("high", ModelCatalog.effortForModelPick(flash, "low"))
        // Other models keep a valid current effort.
        assertEquals("low", ModelCatalog.effortForModelPick(pro, "low"))
        assertEquals("max", ModelCatalog.effortForModelPick(pro, null))
    }
}
