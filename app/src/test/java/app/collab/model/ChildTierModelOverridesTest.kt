package app.collab.model

import app.collab.provider.ProviderCatalog
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ChildTierModelOverridesTest {
    @Test
    fun decodeRejectsBlankAndCorruptJson() {
        assertTrue(ChildTierModelOverrides.decodeOverrides(null).isEmpty())
        assertTrue(ChildTierModelOverrides.decodeOverrides("   ").isEmpty())
        assertTrue(ChildTierModelOverrides.decodeOverrides("{not valid json").isEmpty())
        assertTrue(ChildTierModelOverrides.decodeOverrides("[]").isEmpty())
        assertTrue(ChildTierModelOverrides.decodeOverrides("\"text\"").isEmpty())
    }

    @Test
    fun decodeDropsInvalidEntriesWithoutDiscardingValidOnes() {
        val raw = """
            {
              "small": {"modelId": "k3.1-pro", "effort": "max"},
              "good": {"modelId": "missing-model", "effort": "low"},
              "slow": {"modelId": "k3.2-flash", "effort": "ultra"},
              "huge": {"modelId": "k3.1-pro", "effort": "low"},
              "bad": {"modelId": 42}
            }
        """.trimIndent()
        assertEquals(
            mapOf("small" to ChildTierModelOverride("k3.1-pro", "max")),
            ChildTierModelOverrides.decodeOverrides(raw),
        )
    }

    @Test
    fun encodeDecodeRoundTripsAllAllowlistedModels() {
        val overrides = mapOf(
            "small" to ChildTierModelOverride("k3.1-pro", "low"),
            "good" to ChildTierModelOverride("k3.2-flash", "high"),
            "slow" to ChildTierModelOverride("deepseek-v4.1-flash", "max"),
        )
        val encoded = ChildTierModelOverrides.encodeOverrides(overrides)
        assertEquals(overrides, ChildTierModelOverrides.decodeOverrides(encoded))
    }

    @Test
    fun effectiveOverrideForValidatesCatalogModelAndEffort() {
        val overrides = mapOf(
            "small" to ChildTierModelOverride("k3.1-pro", "max"),
            "good" to ChildTierModelOverride("missing-model", "low"),
            "slow" to ChildTierModelOverride("k3.1-pro", "ultra"),
        )
        assertEquals(
            ChildTierModelOverride("k3.1-pro", "max"),
            ChildTierModelOverrides.effectiveOverrideFor("small", overrides),
        )
        assertNull(ChildTierModelOverrides.effectiveOverrideFor("good", overrides))
        assertNull(ChildTierModelOverrides.effectiveOverrideFor("slow", overrides))
        assertNull(ChildTierModelOverrides.effectiveOverrideFor("huge", overrides))
        assertNull(ChildTierModelOverrides.effectiveOverrideFor("small", emptyMap()))
    }

    @Test
    fun resolveEffectiveUsesOverrideOrNodeValues() {
        val override = ChildTierModelOverrides.resolveEffective(
            tierId = "small",
            nodeModelName = "DeepSeek V4.1 Flash",
            nodeModelId = "deepseek-v4.1-flash",
            nodeProvider = ProviderCatalog.OPENCODE_GO,
            nodeEffort = "low",
            overrides = mapOf("small" to ChildTierModelOverride("k3.1-pro", "max")),
        )
        assertEquals(ChildTierModelOverride("k3.1-pro", "max"), override.override)
        assertEquals("k3.1-pro", override.modelSpec?.modelId)
        assertEquals("Kimi K3.1 Pro", override.displayName)
        assertEquals(ProviderCatalog.KIMI_CODE, override.providerId)
        assertEquals("Kimi Code", override.providerLabel)
        assertEquals(1_048_576L, override.contextWindowTokens)
        assertEquals("max", override.effort)

        val fallback = ChildTierModelOverrides.resolveEffective(
            tierId = "small",
            nodeModelName = "DeepSeek V4.1 Flash",
            nodeModelId = "deepseek-v4.1-flash",
            nodeProvider = ProviderCatalog.OPENCODE_GO,
            nodeEffort = "low",
            overrides = emptyMap(),
        )
        assertNull(fallback.override)
        assertEquals("deepseek-v4.1-flash", fallback.modelSpec?.modelId)
        assertEquals("DeepSeek V4.1 Flash", fallback.displayName)
        assertEquals("OpenCode Go", fallback.providerLabel)
        assertEquals("low", fallback.effort)
    }

    @Test
    fun effortSelectionKeepsOverrideModelOrValidNodeModelOrTierDefault() {
        val override = ChildTierModelOverride("k3.2-flash", "high")
        assertEquals(
            "k3.2-flash",
            ChildTierModelOverrides.effortSelectionModelId("k3.1-pro", "small", override),
        )
        assertEquals(
            "k3.1-pro",
            ChildTierModelOverrides.effortSelectionModelId("k3.1-pro", "small", null),
        )
        assertEquals(
            "deepseek-v4.1-flash",
            ChildTierModelOverrides.effortSelectionModelId("custom-node-model", "small", null),
        )
        assertEquals(
            "deepseek-v4.1-flash",
            ChildTierModelOverrides.effortSelectionModelId("custom-node-model", "good", null),
        )
        assertEquals(
            "k3.1-pro",
            ChildTierModelOverrides.effortSelectionModelId("custom-node-model", "slow", null),
        )
        assertEquals("k3.1-pro", ChildTierModelOverrides.tierDefaultModelId("slow"))
        assertEquals("deepseek-v4.1-flash", ChildTierModelOverrides.tierDefaultModelId("good"))
    }
}
