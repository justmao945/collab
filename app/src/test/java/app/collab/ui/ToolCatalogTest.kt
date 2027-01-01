package app.collab.ui

import app.collab.director.directorToolSpecs
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ToolCatalogTest {
    @Test
    fun registryToolsExposeActionsAndDescribedParameters() {
        val specs = directorToolSpecs()
        val tools = agentContextTools()
        assertTrue("registry must define tools", specs.isNotEmpty())
        assertEquals(specs.map { it.name }, tools.map { it.name })
        for ((spec, tool) in specs.zip(tools)) {
            assertTrue("${spec.name} must declare actions", tool.actions.isNotEmpty())
            assertTrue("${spec.name} must have a summary", tool.summary.isNotBlank())
            for (param in tool.params) {
                assertTrue("${spec.name}.${param.name} needs a type", param.type.isNotBlank())
                assertTrue(
                    "${spec.name}.${param.name} needs a description",
                    param.description.isNotBlank(),
                )
            }
        }
    }

    @Test
    fun taskToolListsActionsAndSchemaParameters() {
        val task = agentContextTools().first { it.name == "task" }
        assertEquals(
            listOf("start", "list", "status", "steer", "cancel", "wait"),
            task.actions,
        )
        assertTrue(task.params.none { it.name == "action" })
        val projectId = task.params.first { it.name == "projectId" }
        assertEquals("string", projectId.type)
        assertTrue(projectId.description.isNotBlank())
        assertFalse(projectId.required)
        val taskIds = task.params.first { it.name == "taskIds" }
        assertEquals("array", taskIds.type)
        val tier = task.params.first { it.name == "tier" }
        assertEquals(listOf("small", "good", "slow"), tier.enum)
        val name = task.params.first { it.name == "name" }
        assertEquals("string", name.type)
        assertTrue(name.description.isNotBlank())
        val taskSpec = directorToolSpecs().first { it.name == "task" }
        val nameProp = taskSpec.parameters["properties"]!!.jsonObject["name"]!!.jsonObject
        assertEquals("string", nameProp["type"]!!.jsonPrimitive.content)
        assertTrue(nameProp["description"]!!.jsonPrimitive.content.isNotBlank())
    }
}
