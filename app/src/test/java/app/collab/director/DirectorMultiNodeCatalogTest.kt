package app.collab.director

import app.collab.model.ChildAgentExecutorIds
import app.collab.model.ChildAgentTier
import kotlinx.coroutines.async
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
class DirectorMultiNodeCatalogTest : DirectorMultiNodeFixture() {
    @Test
    fun agentListAggregatesAllNodesAndFetchesOnlyEmptyCatalogs() = runTest {
        catalogs(
            "node-1",
            listOf(project("p1")),
            listOf(agent(ChildAgentTier.SMALL), agent(ChildAgentTier.GOOD), agent(ChildAgentTier.SLOW)),
        )
        gateway.nodeProjects["node-2"] = listOf(project("p2"))
        gateway.nodeAgents["node-2"] = listOf(agent(ChildAgentTier.SMALL))

        val raw = tool("agent", """{"action":"list"}""")
        val agents = parse(raw)["agents"]!!.jsonArray
        assertEquals(6, agents.size)
        val first = agents[0].jsonObject
        assertEquals(
            setOf(
                "nodeId", "nodeName", "tier", "executor", "profileId", "profileName",
                "configured", "provider", "modelName", "effort", "role",
            ),
            first.keys,
        )
        assertEquals("node-1", first["nodeId"]!!.jsonPrimitive.content)
        assertEquals("Studio", first["nodeName"]!!.jsonPrimitive.content)
        assertEquals("small", first["tier"]!!.jsonPrimitive.content)
        assertEquals("builtin", first["executor"]!!.jsonPrimitive.content)
        assertEquals("small", first["profileId"]!!.jsonPrimitive.content)
        assertEquals("Small Worker", first["profileName"]!!.jsonPrimitive.content)
        assertEquals("opencode-go", first["provider"]!!.jsonPrimitive.content)
        assertEquals("DeepSeek V4.1 Flash", first["modelName"]!!.jsonPrimitive.content)
        assertEquals("low", first["effort"]!!.jsonPrimitive.content)
        assertEquals("", first["role"]!!.jsonPrimitive.content)
        assertEquals(listOf("small", "good", "slow"), agents.take(3).map { it.jsonObject["tier"]!!.jsonPrimitive.content })
        val node2Small = agents[3].jsonObject
        assertEquals("node-2", node2Small["nodeId"]!!.jsonPrimitive.content)
        assertEquals("Laptop", node2Small["nodeName"]!!.jsonPrimitive.content)
        assertEquals("small", node2Small["tier"]!!.jsonPrimitive.content)
        assertEquals(true, node2Small["configured"]!!.jsonPrimitive.content.toBoolean())
        val node2Good = agents[4].jsonObject
        assertEquals("good", node2Good["tier"]!!.jsonPrimitive.content)
        assertEquals("builtin", node2Good["executor"]!!.jsonPrimitive.content)
        // node-2 has no good-tier builtin row, so the profile id is empty rather than synthesized.
        assertEquals("", node2Good["profileId"]!!.jsonPrimitive.content)
        assertEquals(false, node2Good["configured"]!!.jsonPrimitive.content.toBoolean())
        assertTrue(gateway.workerLookups.isEmpty())
        assertTrue(gateway.calls.contains("getProjects:node-2"))
        assertTrue(gateway.calls.contains("getAgents:node-2"))
        assertTrue("cached node-1 catalog must not refetch", gateway.calls.none { it.endsWith(":node-1") })
        assertEquals(listOf("p2"), nodeData.catalog.projects("node-2").map { it.id })
        assertEquals(listOf("small"), nodeData.catalog.agents("node-2").map { it.id })

        // A second call is served from the refreshed in-memory catalog without more Node calls.
        val callsBefore = gateway.calls.size
        tool("agent", """{"action":"list"}""", "second")
        assertEquals(callsBefore, gateway.calls.size)
    }

    @Test
    fun projectListAggregatesAllNodesViaProjectListRoute() = runTest {
        catalogs("node-1", listOf(project("p1", "App One")), listOf(agent()))
        catalogs("node-2", listOf(project("p2", "App Two")), listOf(agent()))
        gateway.projectListHandler = { connection -> nodeData.catalog.projects(connection.nodeId) }

        val projects = parse(tool("project", """{"action":"list"}"""))["projects"]!!.jsonArray
        assertEquals(2, projects.size)
        assertEquals(
            listOf("nodeId", "nodeName", "id", "name", "root", "activeWorkers"),
            projects[0].jsonObject.keys.toList(),
        )
        assertEquals("node-1", projects[0].jsonObject["nodeId"]!!.jsonPrimitive.content)
        assertEquals("Studio", projects[0].jsonObject["nodeName"]!!.jsonPrimitive.content)
        assertEquals("p1", projects[0].jsonObject["id"]!!.jsonPrimitive.content)
        assertEquals("App One", projects[0].jsonObject["name"]!!.jsonPrimitive.content)
        assertEquals("node-2", projects[1].jsonObject["nodeId"]!!.jsonPrimitive.content)
        assertEquals("Laptop", projects[1].jsonObject["nodeName"]!!.jsonPrimitive.content)
        assertEquals("p2", projects[1].jsonObject["id"]!!.jsonPrimitive.content)
        assertEquals(2, gateway.projectListCalls)
    }

    @Test
    fun taskSingleCandidateCreatesWithoutPromptAndRecordsOwnerNode() = runTest {
        catalogs("node-1", listOf(project("p1")), listOf(agent()))
        catalogs("node-2", listOf(project("p2")), listOf(agent()))

        val raw = tool("task", """{"action":"start","projectId":"p1","tier":"small","name":"Build it","brief":"Build it"}""")
        val created = parse(raw)
        assertTrue(created.containsKey("id"))
        assertNull(selection.pending.value)
        assertEquals(listOf("node-1"), gateway.workerCreateNodes)
        val workerId = created["id"]!!.jsonPrimitive.content
        assertEquals("node-1", workers.nodeIdFor(workerId))
        assertNotNull(workers.get(workerId, "node-1"))
    }

    @Test
    fun taskUsesSingleOmpExecutorAcrossAllTiers() = runTest {
        catalogs(
            "node-1",
            listOf(project("p1")),
            listOf(
                agent(ChildAgentTier.SMALL),
                agent(ChildAgentTier.GOOD),
                agent(ChildAgentTier.SLOW),
                agent(ChildAgentTier.SMALL, ChildAgentExecutorIds.OMP),
                agent(ChildAgentTier.GOOD, ChildAgentExecutorIds.OMP),
                agent(ChildAgentTier.SLOW, ChildAgentExecutorIds.OMP),
            ),
        )
        catalogs("node-2", listOf(project("p2")), listOf(agent(ChildAgentTier.SMALL)))
        settings.setChildAgentExecutor(ChildAgentExecutorIds.OMP)

        listOf("small", "good", "slow").forEach { tier ->
            val raw = tool(
                "task",
                """{"action":"start","nodeId":"node-1","projectId":"p1","tier":"$tier","name":"Omp $tier","brief":"Omp $tier"}""",
                "omp-$tier",
            )
            assertTrue(parse(raw).containsKey("id"))
        }
        assertEquals(
            listOf("omp-small", "omp-good", "omp-slow"),
            gateway.workerCreateRequests.map { it.profileId },
        )

        val rawList = tool("agent", """{"action":"list"}""", "omp-list")
        val rows = parse(rawList)["agents"]!!.jsonArray.map { it.jsonObject }
        assertEquals(6, rows.size)
        assertEquals(
            listOf("small", "good", "slow"),
            rows.take(3).map { it["tier"]!!.jsonPrimitive.content },
        )
        assertEquals(
            listOf("omp", "omp", "omp"),
            rows.take(3).map { it["executor"]!!.jsonPrimitive.content },
        )
        assertEquals(
            listOf("omp-small", "omp-good", "omp-slow"),
            rows.take(3).map { it["profileId"]!!.jsonPrimitive.content },
        )
    }

    @Test
    fun taskExplicitNodeIdSkipsPromptWhenSeveralNodesMatch() = runTest {
        catalogs("node-1", listOf(project("p1")), listOf(agent()))
        catalogs("node-2", listOf(project("p1")), listOf(agent()))

        val raw = tool(
            "task",
            """{"action":"start","nodeId":"node-2","projectId":"p1","tier":"small","name":"Build it","brief":"Build it"}""",
        )
        assertTrue(parse(raw).containsKey("id"))
        assertNull(selection.pending.value)
        assertEquals(listOf("node-2"), gateway.workerCreateNodes)
        assertEquals("node-2", workers.nodeIdFor(parse(raw)["id"]!!.jsonPrimitive.content))
    }

    @Test
    fun taskManyCandidatesPromptsUserAndCreatesOnPickedNode() = runTest {
        catalogs("node-1", listOf(project("p1", "Shared")), listOf(agent()))
        catalogs("node-2", listOf(project("p1", "Shared")), listOf(agent()))

        val pendingResult = async {
            tool("task", """{"action":"start","projectId":"p1","tier":"small","name":"Build it","brief":"Build it"}""")
        }
        val request = awaitPending()
        assertEquals(listOf("node-1", "node-2"), request.candidates.map { it.nodeId })
        assertEquals(listOf("Studio", "Laptop"), request.candidates.map { it.nodeName })
        assertEquals(listOf("Shared", "Shared"), request.candidates.map { it.projectName })
        assertTrue(gateway.workerCreateNodes.isEmpty())
        assertTrue(selection.select(request.id, "node-2"))
        val raw = pendingResult.await()
        assertTrue(parse(raw).containsKey("id"))
        assertEquals(listOf("node-2"), gateway.workerCreateNodes)
        assertEquals("node-2", workers.nodeIdFor(parse(raw)["id"]!!.jsonPrimitive.content))
        assertNull(selection.pending.value)
    }

    @Test
    fun taskDismissedPickerReturnsNodeUnspecifiedWithCandidatesAndCreatesNothing() = runTest {
        catalogs("node-1", listOf(project("p1")), listOf(agent()))
        catalogs("node-2", listOf(project("p1")), listOf(agent()))

        val pendingResult = async {
            tool("task", """{"action":"start","projectId":"p1","tier":"small","name":"Build it","brief":"Build it"}""")
        }
        val request = awaitPending()
        assertTrue(selection.dismiss(request.id))
        val raw = pendingResult.await()
        assertEquals("node_unspecified", errorCode(raw))
        val candidates = error(raw)["candidates"]!!.jsonArray
        assertEquals(2, candidates.size)
        assertEquals(
            setOf("nodeId", "nodeName", "profileId", "projectId"),
            candidates[0].jsonObject.keys,
        )
        assertEquals("node-1", candidates[0].jsonObject["nodeId"]!!.jsonPrimitive.content)
        assertEquals("Studio", candidates[0].jsonObject["nodeName"]!!.jsonPrimitive.content)
        assertEquals("small", candidates[0].jsonObject["profileId"]!!.jsonPrimitive.content)
        assertEquals("p1", candidates[0].jsonObject["projectId"]!!.jsonPrimitive.content)
        assertTrue(gateway.workerCreateNodes.isEmpty())
        assertNull(selection.pending.value)
    }

    @Test
    fun taskZeroCandidatesListsAvailableCombosAcrossNodes() = runTest {
        catalogs("node-1", listOf(project("p1")), listOf(agent()))
        catalogs("node-2", listOf(project("p1")), listOf(agent()))

        val raw = tool(
            "task",
            """{"action":"start","nodeId":"node-missing","projectId":"p1","tier":"small","name":"Build it","brief":"Build it"}""",
        )
        assertEquals("no_such_agent_or_project", errorCode(raw))
        val candidates = error(raw)["candidates"]!!.jsonArray
        val available = error(raw)["available"]!!.jsonArray
        assertEquals(2, candidates.size)
        assertEquals(2, available.size)
        assertEquals(
            setOf("nodeId", "nodeName", "profileId", "projectId"),
            candidates[0].jsonObject.keys,
        )
        assertTrue(gateway.workerCreateNodes.isEmpty())

        val missing = tool(
            "task",
            """{"action":"start","projectId":"missing","tier":"small","name":"Build it","brief":"Build it"}""",
            "missing",
        )
        assertEquals("no_such_agent_or_project", errorCode(missing))
        assertEquals(0, error(missing)["candidates"]!!.jsonArray.size)
    }

    @Test
    fun projectReadAmbiguousRequiresNodeIdAndUsesExplicitNode() = runTest {
        catalogs("node-1", listOf(project("p1")), listOf(agent()))
        catalogs("node-2", listOf(project("p1")), listOf(agent()))

        val ambiguous = tool("project", """{"action":"read","projectId":"p1","path":"README.md"}""")
        assertEquals("node_ambiguous", errorCode(ambiguous))
        val candidates = error(ambiguous)["candidates"]!!.jsonArray
        assertEquals(2, candidates.size)
        assertEquals("node-1", candidates[0].jsonObject["nodeId"]!!.jsonPrimitive.content)
        assertTrue(gateway.projectReadCalls.isEmpty())

        val explicit = tool(
            "project",
            """{"action":"read","nodeId":"node-2","projectId":"p1","path":"README.md"}""",
            "explicit",
        )
        assertTrue(parse(explicit).containsKey("content") || !explicit.contains("\"error\""))
        assertEquals(listOf("node-2"), gateway.projectReadCalls.map { it.nodeId })
    }

    @Test
    fun projectReadUniqueProjectResolvesWithoutNodeId() = runTest {
        catalogs("node-1", listOf(project("p1")), listOf(agent()))
        catalogs("node-2", listOf(project("p2")), listOf(agent()))

        tool("project", """{"action":"read","projectId":"p2"}""")
        assertEquals(listOf("node-2"), gateway.projectReadCalls.map { it.nodeId })
    }
}
