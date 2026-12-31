package app.collab.model

import app.collab.FakeSettingsDao
import app.collab.data.SettingsStore
import app.collab.db.SettingEntity
import app.collab.fakeBuiltinAgent
import app.collab.fakeClaudeAgent
import app.collab.fakeOmpAgent
import app.collab.storage.JvmAesGcmCipher
import app.collab.storage.SecretBox
import javax.crypto.KeyGenerator
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ChildAgentTierTest {
    @Test
    fun tiersAreOrderedSmallGoodSlowAndExecutorIdsAreOpen() {
        assertEquals(listOf("small", "good", "slow"), ChildAgentTier.ordered.map { it.id })
        assertEquals(
            listOf(ChildAgentTier.SMALL, ChildAgentTier.GOOD, ChildAgentTier.SLOW),
            ChildAgentTier.ordered,
        )
        assertEquals(listOf("builtin", "omp"), ChildAgentExecutorIds.known)
        assertEquals("omp", ChildAgentExecutorIds.resolve("omp"))
        assertEquals("claude", ChildAgentExecutorIds.resolve("claude"))
        assertEquals("builtin", ChildAgentExecutorIds.resolve("   "))
        assertEquals("builtin", ChildAgentExecutorIds.resolve(null))
        assertEquals("omp", ChildAgentExecutorIds.resolve("", "omp-good"))
        assertEquals("builtin", ChildAgentExecutorIds.resolve("", "small"))
        assertNull(ChildAgentTier.fromId("task"))
    }

    @Test
    fun resolvesTierLenientlyFromFieldsOrIds() {
        assertEquals(ChildAgentTier.GOOD, ChildAgentTier.resolve("good", "good"))
        assertEquals(ChildAgentTier.SLOW, ChildAgentTier.resolve("", "omp-slow"))
        assertEquals(ChildAgentTier.SMALL, ChildAgentTier.resolve(null, "small"))
        assertNull(ChildAgentTier.resolve("", "task"))
    }

    @Test
    fun executorsForTierAreDistinctCatalogExecutorsInOrder() {
        val items = listOf(
            NodeAgentItem("node-1", "Studio", fakeBuiltinAgent(ChildAgentTier.SMALL)),
            NodeAgentItem("node-1", "Studio", fakeOmpAgent(ChildAgentTier.SMALL)),
            NodeAgentItem("node-2", "Laptop", fakeClaudeAgent(ChildAgentTier.SMALL)),
            NodeAgentItem("node-2", "Laptop", fakeBuiltinAgent(ChildAgentTier.SMALL)),
            NodeAgentItem("node-2", "Laptop", fakeClaudeAgent(ChildAgentTier.GOOD)),
            NodeAgentItem("node-1", "Studio", fakeBuiltinAgent(ChildAgentTier.SLOW)),
        )
        assertEquals(listOf("builtin", "omp", "claude"), items.executorsFor(ChildAgentTier.SMALL))
        assertEquals(listOf("claude"), items.executorsFor(ChildAgentTier.GOOD))
        assertEquals(listOf("builtin"), items.executorsFor(ChildAgentTier.SLOW))

        assertEquals(
            listOf("node-2:claude-small"),
            items.agentsFor(ChildAgentTier.SMALL, "claude").map { "${it.nodeId}:${it.id}" },
        )
        assertEquals(
            listOf("node-1:omp-small"),
            items.agentsFor(ChildAgentTier.SMALL, "omp").map { "${it.nodeId}:${it.id}" },
        )

        val builtin = groupChildAgentsByTier(items, ChildAgentExecutorIds.BUILTIN)
        assertEquals(
            listOf(ChildAgentTier.SMALL, ChildAgentTier.GOOD, ChildAgentTier.SLOW),
            builtin.keys.toList(),
        )
        assertEquals(
            listOf("node-1:small", "node-2:small"),
            builtin.getValue(ChildAgentTier.SMALL).map { "${it.nodeId}:${it.id}" },
        )
        assertTrue(builtin.getValue(ChildAgentTier.GOOD).isEmpty())
        assertEquals(
            listOf("node-1:slow"),
            builtin.getValue(ChildAgentTier.SLOW).map { "${it.nodeId}:${it.id}" },
        )

        val claude = groupChildAgentsByTier(items, "claude")
        assertEquals(
            listOf("node-2:claude-small"),
            claude.getValue(ChildAgentTier.SMALL).map { "${it.nodeId}:${it.id}" },
        )
        assertEquals(
            listOf("node-2:claude-good"),
            claude.getValue(ChildAgentTier.GOOD).map { "${it.nodeId}:${it.id}" },
        )
        assertTrue(claude.getValue(ChildAgentTier.SLOW).isEmpty())
    }

    @Test
    fun catalogExecutorsAndModelNamesFollowHierarchyOrder() {
        val items = listOf(
            NodeAgentItem("node-1", "Studio", fakeOmpAgent(ChildAgentTier.SMALL)),
            NodeAgentItem("node-1", "Studio", fakeBuiltinAgent(ChildAgentTier.SMALL)),
            NodeAgentItem("node-1", "Studio", fakeClaudeAgent(ChildAgentTier.SMALL)),
            NodeAgentItem("node-2", "Laptop", fakeClaudeAgent(ChildAgentTier.GOOD)),
            NodeAgentItem("node-2", "Laptop", fakeBuiltinAgent(ChildAgentTier.GOOD)),
            NodeAgentItem("node-2", "Laptop", fakeOmpAgent(ChildAgentTier.SLOW)),
            NodeAgentItem("node-2", "Laptop", fakeBuiltinAgent(ChildAgentTier.SLOW)),
        )
        assertEquals(listOf("builtin", "omp", "claude"), items.catalogExecutors())
        assertEquals(
            listOf("DeepSeek V4.1 Flash", "Kimi K3.1 Pro"),
            items.distinctModelNames("builtin"),
        )
        assertEquals(listOf("Kimi K3.2 Flash"), items.distinctModelNames("omp"))
        assertEquals(listOf("Claude Sonnet"), items.distinctModelNames("claude"))
        assertEquals(listOf("Kimi K3.2 Flash"), items.distinctResolvedModelNames("omp"))
        val unresolved = listOf(
            NodeAgentItem("node-1", "Studio", fakeOmpAgent(ChildAgentTier.SMALL, resolved = false)),
        )
        assertEquals(listOf("omp default"), unresolved.distinctModelNames("omp"))
        assertTrue(unresolved.distinctResolvedModelNames("omp").isEmpty())
    }

    @Test
    fun agentForMatchesCatalogRowByTierAndExecutorAndSkipsAbsentExecutors() {
        val agents = listOf(
            fakeBuiltinAgent(ChildAgentTier.SMALL),
            fakeOmpAgent(ChildAgentTier.SMALL),
            fakeClaudeAgent(ChildAgentTier.SMALL),
            fakeBuiltinAgent(ChildAgentTier.GOOD),
        )
        assertEquals("small", agents.agentFor(ChildAgentTier.SMALL, "builtin")?.id)
        assertEquals("omp-small", agents.agentFor(ChildAgentTier.SMALL, "omp")?.id)
        assertEquals("claude-small", agents.agentFor(ChildAgentTier.SMALL, "claude")?.id)
        assertEquals("good", agents.agentFor(ChildAgentTier.GOOD, "builtin")?.id)
        assertNull(agents.agentFor(ChildAgentTier.GOOD, "claude"))
        assertNull(agents.agentFor(ChildAgentTier.SLOW, "builtin"))
    }

    @Test
    fun singlePreferenceDecodesPlainJsonLegacyFallbackAndDefault() {
        assertEquals("builtin", ChildAgentExecutorPrefs.default())
        assertEquals("builtin", ChildAgentExecutorPrefs.decode(null))
        assertEquals("builtin", ChildAgentExecutorPrefs.decode(""))
        assertEquals("builtin", ChildAgentExecutorPrefs.decode("   "))
        assertEquals("builtin", ChildAgentExecutorPrefs.decode("not json"))
        assertEquals("builtin", ChildAgentExecutorPrefs.decode("""{"small":"omp"}"""))
        assertEquals("claude", ChildAgentExecutorPrefs.decode("claude"))
        assertEquals("claude", ChildAgentExecutorPrefs.decode("  claude  "))
        assertEquals("claude", ChildAgentExecutorPrefs.decode("\"claude\""))
        assertEquals("omp", ChildAgentExecutorPrefs.decode("omp"))
        assertEquals("claude", ChildAgentExecutorPrefs.encode("claude"))
        assertEquals(
            "claude",
            ChildAgentExecutorPrefs.decode(ChildAgentExecutorPrefs.encode("claude")),
        )
        // Legacy per-tier map is read for its small value only when the new key is absent.
        assertEquals(
            "omp",
            ChildAgentExecutorPrefs.decode(null, """{"small":"omp","good":"builtin"}"""),
        )
        assertEquals(
            "claude",
            ChildAgentExecutorPrefs.decode(null, """{"small":"claude"}"""),
        )
        assertEquals("builtin", ChildAgentExecutorPrefs.decode(null, """{"good":"omp"}"""))
        assertEquals("builtin", ChildAgentExecutorPrefs.decode(null, """{"small":""}"""))
        assertEquals("builtin", ChildAgentExecutorPrefs.decode(null, "not json"))
        assertEquals("builtin", ChildAgentExecutorPrefs.decode(null, null))
        assertEquals("builtin", ChildAgentExecutorPrefs.decode("", """{"small":"omp"}"""))
        assertEquals(
            "claude",
            ChildAgentExecutorPrefs.decode("\"claude\"", """{"small":"omp"}"""),
        )
    }

    @Test
    fun settingsStorePersistsSingleExecutorAndReadsLegacyMapWithoutDeletingIt() = runTest {
        val dao = FakeSettingsDao()
        val store = SettingsStore(
            dao,
            SecretBox(JvmAesGcmCipher(KeyGenerator.getInstance("AES").apply { init(256) }.generateKey())),
        )
        assertEquals("builtin", store.getChildAgentExecutor())

        store.setChildAgentExecutor("claude")
        assertEquals("claude", dao.get(SettingsStore.KEY_CHILD_AGENT_EXECUTOR))
        assertEquals("claude", store.getChildAgentExecutor())
        assertEquals("claude", store.observeChildAgentExecutor().first())

        store.setChildAgentExecutor("omp")
        assertEquals("omp", dao.get(SettingsStore.KEY_CHILD_AGENT_EXECUTOR))

        // Legacy per-tier map alone supplies the small-tier executor and is left untouched.
        dao.delete(SettingsStore.KEY_CHILD_AGENT_EXECUTOR)
        val legacy = """{"small":"claude","good":"builtin","slow":"builtin"}"""
        dao.put(SettingEntity(SettingsStore.KEY_CHILD_AGENT_EXECUTORS_LEGACY, legacy))
        assertEquals("claude", store.getChildAgentExecutor())
        assertEquals(legacy, dao.get(SettingsStore.KEY_CHILD_AGENT_EXECUTORS_LEGACY))

        // Once the new key exists it wins over the legacy row.
        store.setChildAgentExecutor("omp")
        assertEquals("omp", store.getChildAgentExecutor())
        assertEquals(legacy, dao.get(SettingsStore.KEY_CHILD_AGENT_EXECUTORS_LEGACY))

        // Corrupted values never break decoding.
        dao.put(SettingEntity(SettingsStore.KEY_CHILD_AGENT_EXECUTOR, "{not-json"))
        assertEquals("builtin", store.getChildAgentExecutor())
    }

    @Test
    fun nodeAgentDtosDecodeNewTierFieldsLenientlyAndOmpDetailOmitsContext() {
        val json = kotlinx.serialization.json.Json { ignoreUnknownKeys = true; coerceInputValues = true }
        val legacy = json.decodeFromString(
            NodeAgent.serializer(),
            """{"id":"small","name":"Small Worker"}""",
        )
        assertEquals("", legacy.tier)
        assertEquals("", legacy.executor)
        assertEquals("", legacy.role)
        assertTrue(legacy.configured)

        val ompAgent = json.decodeFromString(
            NodeAgent.serializer(),
            """{"id":"omp-small","name":"omp Small","description":"Runs small","provider":"omp",""" +
                """"modelAlias":"omp","modelName":"omp default","modelId":"","effort":"","revision":1,""" +
                """"tier":"small","executor":"omp","role":"smol","configured":false}""",
        )
        assertEquals("small", ompAgent.tier)
        assertEquals("omp", ompAgent.executor)
        assertEquals("smol", ompAgent.role)
        assertEquals(false, ompAgent.configured)

        val ompDetail = json.decodeFromString(
            NodeAgentDetail.serializer(),
            """{"id":"omp-small","name":"omp Small","description":"Runs small","provider":"omp",""" +
                """"modelAlias":"omp","modelName":"omp default","modelId":"","effort":"","revision":1,""" +
                """"tier":"small","executor":"omp","role":"smol","configured":true,"tools":[]}""",
        )
        assertEquals(0, ompDetail.contextWindow)
        assertEquals("", ompDetail.prompt)
        assertTrue(ompDetail.tools.isEmpty())
    }
}
