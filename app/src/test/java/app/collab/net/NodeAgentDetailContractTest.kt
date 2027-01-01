package app.collab.net

import app.collab.model.NodeAgent
import app.collab.model.NodeAgentDetail
import app.collab.model.NodeAgentTool
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class NodeAgentDetailContractTest {
    @Test
    fun decodesExactReadOnlyAgentDetailContractIncludingToolsAndPrompt() {
        val json = Json { ignoreUnknownKeys = true; coerceInputValues = true }
        val raw = """
            {
              "id":"slow","name":"Slow Worker","description":"Deep analysis",
              "provider":"kimi-code","modelAlias":"k3.1-pro","modelName":"Kimi K3.1 Pro",
              "modelId":"k3.1-pro","effort":"max","revision":3,
              "tier":"slow","executor":"builtin","role":"","configured":true,
              "contextWindow":1048576,
              "contextThresholdPercent":50,"prompt":"You are a child agent.",
              "tools":[{"name":"read","description":"Read a file"},{"name":"bash","description":"Run commands"}]
            }
        """.trimIndent()
        val detail = json.decodeFromString(NodeAgentDetail.serializer(), raw)
        assertEquals("slow", detail.id)
        assertEquals("slow", detail.tier)
        assertEquals("builtin", detail.executor)
        assertEquals("", detail.role)
        assertTrue(detail.configured)
        assertEquals("Deep analysis", detail.description)
        assertEquals("kimi-code", detail.provider)
        assertEquals("k3.1-pro", detail.modelAlias)
        assertEquals("Kimi K3.1 Pro", detail.modelName)
        assertEquals("k3.1-pro", detail.modelId)
        assertEquals("max", detail.effort)
        assertEquals(3, detail.revision)
        assertEquals(1_048_576, detail.contextWindow)
        assertEquals(50, detail.contextThresholdPercent)
        assertEquals("You are a child agent.", detail.prompt)
        assertEquals(
            listOf(NodeAgentTool("read", "Read a file"), NodeAgentTool("bash", "Run commands")),
            detail.tools,
        )
        assertTrue(detail.prompt.isNotEmpty())
    }

    @Test
    fun encodesExpectedDetailFields() {
        val obj = NodeJson.encodeToJsonElement(
            NodeAgentDetail.serializer(),
            NodeAgentDetail(
                id = "small",
                name = "Small Worker",
                provider = "opencode-go",
                modelAlias = "deepseek-v4.1-flash",
                modelName = "DeepSeek V4.1 Flash",
                modelId = "deepseek-v4.1-flash",
                effort = "low",
                revision = 1,
                tier = "small",
                executor = "builtin",
                role = "",
                configured = true,
                contextWindow = 1_048_576,
                contextThresholdPercent = 50,
                prompt = "prompt",
                tools = listOf(NodeAgentTool("read", "Read a file")),
            ),
        ) as JsonObject
        assertEquals("small", obj["id"]!!.jsonPrimitive.content)
        assertEquals("small", obj["tier"]!!.jsonPrimitive.content)
        assertEquals("builtin", obj["executor"]!!.jsonPrimitive.content)
        assertEquals("", obj["role"]!!.jsonPrimitive.content)
        assertTrue(obj["configured"]!!.jsonPrimitive.content.toBoolean())
        assertEquals(50, obj["contextThresholdPercent"]!!.jsonPrimitive.int)
        assertEquals("prompt", obj["prompt"]!!.jsonPrimitive.content)
        assertEquals("read", obj["tools"]!!.let { it as kotlinx.serialization.json.JsonArray }[0].let { it as JsonObject }["name"]!!.jsonPrimitive.content)
    }

    @Test
    fun missingContextThresholdDefaultsToFixedRuntimePercent() {
        val json = Json { ignoreUnknownKeys = true; coerceInputValues = true }
        val raw = """
            {
              "id":"small","name":"Small Worker","description":"Builds implementation",
              "provider":"opencode-go","modelAlias":"deepseek-v4.1-flash",
              "modelName":"DeepSeek V4.1 Flash","modelId":"deepseek-v4.1-flash","effort":"low",
              "revision":1,"tier":"small","executor":"builtin","role":"","configured":true,
              "contextWindow":1000000,
              "prompt":"You are a child agent.","tools":[]
            }
        """.trimIndent()
        val detail = json.decodeFromString(NodeAgentDetail.serializer(), raw)
        assertEquals(50, detail.contextThresholdPercent)
        assertEquals(50, app.collab.model.DEFAULT_THRESHOLD_PERCENT)
        val configured = json.decodeFromString(
            NodeAgentDetail.serializer(),
            """{"id":"small","executor":"builtin","contextWindow":1000000,""" +
                """"contextThresholdPercent":62}""",
        )
        assertEquals(62, configured.contextThresholdPercent)
    }

    @Test
    fun ompDetailOmitsContextPromptAndToolsAndUsesLenientDefaults() {
        val json = Json { ignoreUnknownKeys = true; coerceInputValues = true }
        val omp = json.decodeFromString(
            NodeAgentDetail.serializer(),
            """{"id":"omp-good","name":"omp Good","description":"Runs good via omp",""" +
                """"provider":"omp","modelAlias":"omp","modelName":"omp default","modelId":"",""" +
                """"effort":"","revision":1,"tier":"good","executor":"omp","role":"task",""" +
                """"configured":true,"tools":[]}""",
        )
        assertEquals("omp", omp.provider)
        assertEquals("omp", omp.executor)
        assertEquals("task", omp.role)
        assertEquals("omp default", omp.modelName)
        assertEquals("", omp.effort)
        assertEquals(0, omp.contextWindow)
        assertEquals(50, omp.contextThresholdPercent)
        assertEquals("", omp.prompt)
        assertTrue(omp.tools.isEmpty())

        val legacy = json.decodeFromString(NodeAgent.serializer(), """{"id":"legacy"}""")
        assertEquals("", legacy.tier)
        assertEquals("", legacy.executor)
        assertEquals("", legacy.role)
        assertTrue(legacy.configured)
    }
}
