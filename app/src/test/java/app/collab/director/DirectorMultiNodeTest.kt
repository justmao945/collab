package app.collab.director

import app.collab.FakeNodeDataStore
import app.collab.FakeNodeGateway
import app.collab.FakePendingPromptDao
import app.collab.FakeSettingsDao
import app.collab.FakeTimelineDao
import app.collab.FakeTodoDao
import app.collab.FakeTriggerDao
import app.collab.InlineTestRunner
import app.collab.TEST_CHANNEL_KEY
import app.collab.data.ChatStore
import app.collab.data.SettingsStore
import app.collab.data.TodoStore
import app.collab.data.WorkerSummaryStore
import app.collab.fakeBuiltinAgent
import app.collab.fakeOmpAgent
import app.collab.model.ChildAgentExecutorId
import app.collab.model.ChildAgentExecutorIds
import app.collab.model.ChildAgentTier
import app.collab.model.ModelToolCall
import app.collab.model.NodeAgent
import app.collab.model.PairedNode
import app.collab.model.ProjectInfo
import app.collab.model.WorkerSummary
import app.collab.net.NodeException
import app.collab.net.NodeJson
import app.collab.storage.JvmAesGcmCipher
import app.collab.storage.SecretBox
import app.collab.testLanEndpoint
import app.collab.testPairedNode
import javax.crypto.KeyGenerator
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

class DirectorMultiNodeTest {
    private lateinit var nodeData: FakeNodeDataStore
    private lateinit var gateway: FakeNodeGateway
    private lateinit var workers: WorkerSummaryStore
    private lateinit var selection: NodeSelectionConfirmationCoordinator
    private lateinit var tools: DirectorTools
    private lateinit var settings: SettingsStore
    private lateinit var node1: PairedNode
    private lateinit var node2: PairedNode

    @Before
    fun setUp() {
        node1 = testPairedNode(
            nodeId = "node-1",
            nodeName = "Studio",
            deviceId = "device-1",
            token = "token-1",
        ).copy(key = TEST_CHANNEL_KEY, endpoints = listOf(testLanEndpoint("127.0.0.1", 7443)))
        node2 = testPairedNode(
            nodeId = "node-2",
            nodeName = "Laptop",
            deviceId = "device-2",
            token = "token-2",
        ).copy(key = TEST_CHANNEL_KEY, endpoints = listOf(testLanEndpoint("127.0.0.2", 7443)))
        nodeData = FakeNodeDataStore(paired = node1).also { it.addPaired(node2) }
        gateway = FakeNodeGateway()
        workers = WorkerSummaryStore()
        selection = NodeSelectionConfirmationCoordinator()
        val keyGen = KeyGenerator.getInstance("AES").apply { init(256) }
        settings = SettingsStore(
            FakeSettingsDao(),
            SecretBox(JvmAesGcmCipher(keyGen.generateKey())),
        )
        tools = DirectorTools(
            todos = TodoStore(FakeTodoDao(), clock = { 1000L }),
            settings = settings,
            cache = nodeData,
            workers = workers,
            gateway = gateway,
            directorGateway = FakeKimiGateway(),
            chat = ChatStore(
                timelineDao = FakeTimelineDao(),
                pendingPromptDao = FakePendingPromptDao(),
                triggerDao = FakeTriggerDao(),
                transactions = InlineTestRunner,
                clock = { 1000L },
            ),
            clock = { 1000L },
            nodeSelectionConfirmation = selection,
        )
    }

    private fun catalogs(
        nodeId: String,
        projects: List<ProjectInfo>,
        agents: List<NodeAgent>,
    ) {
        nodeData.catalog.replace(nodeId, projects, agents)
    }

    private fun project(id: String, name: String = id) =
        ProjectInfo(id = id, name = name, root = "/work/$id", activeWorkers = 0)

    private fun agent(
        tier: ChildAgentTier = ChildAgentTier.SMALL,
        executor: ChildAgentExecutorId = ChildAgentExecutorIds.BUILTIN,
        configured: Boolean = true,
    ): NodeAgent = if (executor == ChildAgentExecutorIds.BUILTIN) {
        fakeBuiltinAgent(tier).copy(configured = configured)
    } else {
        fakeOmpAgent(tier, configured)
    }

    private fun worker(id: String, status: String = "running") = WorkerSummary(
        id = id,
        name = "Worker $id",
        projectId = "p1",
        profileId = "small",
        status = status,
        createdAt = 1000,
        updatedAt = 1000,
    )

    private suspend fun tool(name: String, args: String, callId: String = "call-$name") =
        tools.execute(ModelToolCall(id = callId, name = name, arguments = args), "assistant:1")

    private suspend fun awaitPending(): PendingNodeSelectionRequest = withTimeout(2_000) {
        while (selection.pending.value == null) delay(5)
        selection.pending.value!!
    }

    private fun parse(raw: String): JsonObject = NodeJson.parseToJsonElement(raw) as JsonObject

    private fun error(raw: String): JsonObject =
        parse(raw)["error"]!!.jsonObject

    private fun errorCode(raw: String): String = error(raw)["code"]!!.jsonPrimitive.content

    @Test
    fun agentListAggregatesAllNodesAndFetchesOnlyEmptyCatalogs() = runTest {
        catalogs(
            "node-1",
            listOf(project("p1")),
            listOf(agent(ChildAgentTier.SMALL), agent(ChildAgentTier.GOOD), agent(ChildAgentTier.SLOW)),
        )
        gateway.nodeProjects["node-2"] = listOf(project("p2"))
        gateway.nodeAgents["node-2"] = listOf(agent(ChildAgentTier.SMALL))

        val raw = tool("agent_list", "{}")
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
        tool("agent_list", "{}", "second")
        assertEquals(callsBefore, gateway.calls.size)
    }

    @Test
    fun projectListAggregatesAllNodesWithLabelsAndFetchesCatalogs() = runTest {
        catalogs("node-1", listOf(project("p1", "App One")), listOf(agent()))
        gateway.nodeProjects["node-2"] = listOf(project("p2", "App Two"))
        gateway.nodeAgents["node-2"] = listOf(agent())

        val projects = parse(tool("project_list", "{}"))["projects"]!!.jsonArray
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
        assertEquals(listOf("p2"), nodeData.catalog.projects("node-2").map { it.id })
        assertEquals(listOf("small"), nodeData.catalog.agents("node-2").map { it.id })
    }

    @Test
    fun taskSingleCandidateCreatesWithoutPromptAndRecordsOwnerNode() = runTest {
        catalogs("node-1", listOf(project("p1")), listOf(agent()))
        catalogs("node-2", listOf(project("p2")), listOf(agent()))

        val raw = tool("task", """{"projectId":"p1","tier":"small","brief":"Build it"}""")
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
                """{"nodeId":"node-1","projectId":"p1","tier":"$tier","brief":"Omp $tier"}""",
                "omp-$tier",
            )
            assertTrue(parse(raw).containsKey("id"))
        }
        assertEquals(
            listOf("omp-small", "omp-good", "omp-slow"),
            gateway.workerCreateRequests.map { it.profileId },
        )

        val rawList = tool("agent_list", "{}", "omp-list")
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
            """{"nodeId":"node-2","projectId":"p1","tier":"small","brief":"Build it"}""",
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
            tool("task", """{"projectId":"p1","tier":"small","brief":"Build it"}""")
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
            tool("task", """{"projectId":"p1","tier":"small","brief":"Build it"}""")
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
            """{"nodeId":"node-missing","projectId":"p1","tier":"small","brief":"Build it"}""",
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
            """{"projectId":"missing","tier":"small","brief":"Build it"}""",
            "missing",
        )
        assertEquals("no_such_agent_or_project", errorCode(missing))
        assertEquals(0, error(missing)["candidates"]!!.jsonArray.size)
    }

    @Test
    fun projectReadAmbiguousRequiresNodeIdAndUsesExplicitNode() = runTest {
        catalogs("node-1", listOf(project("p1")), listOf(agent()))
        catalogs("node-2", listOf(project("p1")), listOf(agent()))

        val ambiguous = tool("project_read", """{"projectId":"p1","path":"README.md"}""")
        assertEquals("node_ambiguous", errorCode(ambiguous))
        val candidates = error(ambiguous)["candidates"]!!.jsonArray
        assertEquals(2, candidates.size)
        assertEquals("node-1", candidates[0].jsonObject["nodeId"]!!.jsonPrimitive.content)
        assertTrue(gateway.readProjectNodes.isEmpty())

        val explicit = tool(
            "project_read",
            """{"nodeId":"node-2","projectId":"p1","path":"README.md"}""",
            "explicit",
        )
        assertTrue(parse(explicit).containsKey("content") || !explicit.contains("\"error\""))
        assertEquals(listOf("node-2"), gateway.readProjectNodes)
    }

    @Test
    fun projectReadUniqueProjectResolvesWithoutNodeId() = runTest {
        catalogs("node-1", listOf(project("p1")), listOf(agent()))
        catalogs("node-2", listOf(project("p2")), listOf(agent()))

        tool("project_read", """{"projectId":"p2"}""")
        assertEquals(listOf("node-2"), gateway.readProjectNodes)
    }

    @Test
    fun knownWorkerUsesStoreNodeWithoutSearchingOtherNodes() = runTest {
        workers.replaceAuthoritative("node-1", listOf(worker("w1", "idle")))
        gateway.nodeWorkers["node-1"] = listOf(worker("w1", "idle"))
        gateway.nodeWorkers["node-2"] = listOf(worker("w1", "running"))

        val raw = tool("task_status", """{"workerId":"w1"}""")
        assertEquals("idle", parse(raw)["status"]!!.jsonPrimitive.content)
        assertEquals(listOf("node-1" to "w1"), gateway.workerLookups)
        assertEquals("node-1", workers.nodeIdFor("w1"))
        assertEquals("idle", workers.get("w1", "node-1")?.status)
        assertNull(workers.get("w1", "node-2"))
    }

    @Test
    fun unknownWorkerQueriesAllNodesInParallelAndResolvesUniqueOwner() = runTest {
        var inFlight = 0
        var maxInFlight = 0
        gateway.getWorkerConnectionHandler = { connection, id ->
            inFlight++
            maxInFlight = maxOf(maxInFlight, inFlight)
            try {
                delay(10)
                if (connection.nodeId == "node-2") worker(id, "idle") else {
                    throw NodeException(404, "not_found", "missing")
                }
            } finally {
                inFlight--
            }
        }

        val raw = tool("task_status", """{"workerId":"w-remote"}""")
        assertEquals("w-remote", parse(raw)["id"]!!.jsonPrimitive.content)
        assertEquals(2, maxInFlight)
        assertEquals(setOf("node-1", "node-2"), gateway.workerLookups.map { it.first }.toSet())
        assertEquals("node-2", workers.nodeIdFor("w-remote"))
        assertNotNull(workers.get("w-remote", "node-2"))
    }

    @Test
    fun unknownWorkerOnEveryNodeReturnsUnknownTask() = runTest {
        val raw = tool("task_status", """{"workerId":"missing"}""")
        assertEquals("unknown_task", errorCode(raw))
        assertEquals(setOf("node-1", "node-2"), gateway.workerLookups.map { it.first }.toSet())
        assertTrue(workers.snapshot().isEmpty())
    }

    @Test
    fun ambiguousWorkerReturnsNodeAmbiguousWithCandidates() = runTest {
        gateway.nodeWorkers["node-1"] = listOf(worker("same", "idle"))
        gateway.nodeWorkers["node-2"] = listOf(worker("same", "idle"))

        val raw = tool("task_status", """{"workerId":"same"}""")
        assertEquals("node_ambiguous", errorCode(raw))
        val candidates = error(raw)["candidates"]!!.jsonArray
        assertEquals(2, candidates.size)
        assertEquals("node-1", candidates[0].jsonObject["nodeId"]!!.jsonPrimitive.content)
        assertEquals("same", candidates[0].jsonObject["workerId"]!!.jsonPrimitive.content)
        assertTrue(workers.snapshot().isEmpty())
        assertEquals(setOf("node-1", "node-2"), gateway.workerLookups.map { it.first }.toSet())
    }

    @Test
    fun steerAndCancelResolveUnknownWorkerToOwningNode() = runTest {
        gateway.nodeWorkers["node-2"] = listOf(worker("w-remote"))
        val cancelCoordinator = TaskCancelConfirmationCoordinator()
        val cancelTools = DirectorTools(
            todos = TodoStore(FakeTodoDao(), clock = { 1000L }),
            settings = SettingsStore(
                FakeSettingsDao(),
                SecretBox(JvmAesGcmCipher(KeyGenerator.getInstance("AES").apply { init(256) }.generateKey())),
            ),
            cache = nodeData,
            workers = workers,
            gateway = gateway,
            directorGateway = FakeKimiGateway(),
            chat = ChatStore(
                timelineDao = FakeTimelineDao(),
                pendingPromptDao = FakePendingPromptDao(),
                triggerDao = FakeTriggerDao(),
                transactions = InlineTestRunner,
                clock = { 1000L },
            ),
            clock = { 1000L },
            cancelConfirmation = cancelCoordinator,
        )
        val cancelPending = async {
            cancelTools.execute(
                ModelToolCall("cancel-remote", "task_cancel", """{"workerId":"w-remote"}"""),
                "assistant:1",
            )
        }
        val cancelRequest = withTimeout(2_000) {
            while (cancelCoordinator.pending.value == null) delay(5)
            cancelCoordinator.pending.value!!
        }
        assertTrue(cancelCoordinator.confirm(cancelRequest.id))
        val cancelled = parse(cancelPending.await())
        assertEquals("w-remote", cancelled["id"]!!.jsonPrimitive.content)
        assertEquals(listOf("node-2"), gateway.workerAbortNodes)
        assertEquals("node-2", workers.nodeIdFor("w-remote"))

        val steer = cancelTools.execute(
            ModelToolCall("steer-remote", "task_steer", """{"workerId":"w-remote","message":"Focus"}"""),
            "assistant:1",
        )
        assertTrue(parse(steer).containsKey("id"))
        assertEquals(listOf("node-2"), gateway.workerSteerNodes)
    }

}
