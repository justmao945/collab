package app.collab.net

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
              "id":"task","name":"Task","description":"Builds implementation",
              "provider":"kimi-code","modelAlias":"k3.1-pro","modelName":"Kimi K3.1 Pro",
              "modelId":"k3.1-pro","effort":"max","revision":3,"contextWindow":1048576,
              "contextThresholdPercent":50,"prompt":"You are a child agent.",
              "tools":[{"name":"read","description":"Read a file"},{"name":"bash","description":"Run commands"}]
            }
        """.trimIndent()
        val detail = json.decodeFromString(NodeAgentDetail.serializer(), raw)
        assertEquals("task", detail.id)
        assertEquals("Builds implementation", detail.description)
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
                id = "task",
                name = "Task",
                provider = "kimi-code",
                modelAlias = "k3.1-pro",
                modelName = "Kimi K3.1 Pro",
                modelId = "k3.1-pro",
                effort = "max",
                revision = 1,
                contextWindow = 1_048_576,
                contextThresholdPercent = 50,
                prompt = "prompt",
                tools = listOf(NodeAgentTool("read", "Read a file")),
            ),
        ) as JsonObject
        assertEquals("task", obj["id"]!!.jsonPrimitive.content)
        assertEquals(50, obj["contextThresholdPercent"]!!.jsonPrimitive.int)
        assertEquals("prompt", obj["prompt"]!!.jsonPrimitive.content)
        assertEquals("read", obj["tools"]!!.let { it as kotlinx.serialization.json.JsonArray }[0].let { it as JsonObject }["name"]!!.jsonPrimitive.content)
    }

    @Test
    fun missingContextThresholdDefaultsToFixedRuntimePercent() {
        val json = Json { ignoreUnknownKeys = true; coerceInputValues = true }
        val raw = """
            {
              "id":"task","name":"Task","description":"Builds implementation",
              "provider":"kimi-code","modelAlias":"k3.1-pro","modelName":"Kimi K3.1 Pro",
              "modelId":"k3.1-pro","effort":"max","revision":1,"contextWindow":1000000,
              "prompt":"You are a child agent.","tools":[]
            }
        """.trimIndent()
        val detail = json.decodeFromString(NodeAgentDetail.serializer(), raw)
        assertEquals(50, detail.contextThresholdPercent)
        assertEquals(50, app.collab.model.DEFAULT_THRESHOLD_PERCENT)
    }
}
