package app.collab.director

import app.collab.TEST_CHANNEL_KEY
import app.collab.testLanEndpoint
import app.collab.FakeDocumentDao
import app.collab.FakePendingPromptDao
import app.collab.FakeNodeDataStore
import app.collab.FakeNodeGateway
import app.collab.FakeSettingsDao
import app.collab.FakeTimelineDao
import app.collab.FakeTodoDao
import app.collab.FakeTriggerDao
import app.collab.InlineTestRunner
import app.collab.data.ChatStore
import app.collab.data.SettingsStore
import app.collab.data.TodoStore
import app.collab.data.WorkerSummaryStore
import app.collab.model.AgentSettings
import app.collab.model.ModelToolCall
import app.collab.model.PairedNode
import app.collab.model.ProjectInfo
import app.collab.model.WorkerCreateRequest
import app.collab.model.WorkerSummary
import app.collab.provider.ProviderCatalog
import app.collab.storage.JvmAesGcmCipher
import app.collab.storage.SecretBox
import javax.crypto.KeyGenerator
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

class DirectorToolsTest {
    private lateinit var todoDao: FakeTodoDao
    private lateinit var documentDao: FakeDocumentDao
    private lateinit var settingsDao: FakeSettingsDao
    private lateinit var timelineDao: FakeTimelineDao
    private lateinit var nodeData: FakeNodeDataStore
    private lateinit var nodeGateway: FakeNodeGateway
    private lateinit var workers: WorkerSummaryStore
    private lateinit var kimiGateway: FakeKimiGateway
    private lateinit var chatStore: ChatStore
    private lateinit var settingsStore: SettingsStore
    private lateinit var tools: DirectorTools
    private lateinit var cancelConfirmation: TaskCancelConfirmationCoordinator
    private var now = 1000L

    @Before
    fun setUp() {
        todoDao = FakeTodoDao()
        documentDao = FakeDocumentDao()
        settingsDao = FakeSettingsDao()
        timelineDao = FakeTimelineDao()
        nodeData = FakeNodeDataStore(
            paired = PairedNode(
                nodeId = "node-1",
                key = TEST_CHANNEL_KEY,
                endpoints = listOf(testLanEndpoint("collab.example", 7443)),

                nodeName = "Test",
                deviceId = "device-1",
                token = "token-1",
                pairedAt = 1,
            ),
        )
        nodeGateway = FakeNodeGateway()
        kimiGateway = FakeKimiGateway()
        chatStore = ChatStore(
            timelineDao = timelineDao,
            pendingPromptDao = FakePendingPromptDao(),
            triggerDao = FakeTriggerDao(),
            transactions = InlineTestRunner,
            clock = { now },
        )
        val keyGen = KeyGenerator.getInstance("AES").apply { init(256) }
        settingsStore = SettingsStore(
            settingsDao,
            SecretBox(JvmAesGcmCipher(keyGen.generateKey())),
        )
        cancelConfirmation = TaskCancelConfirmationCoordinator()
        workers = WorkerSummaryStore()
        tools = DirectorTools(
            todos = TodoStore(todoDao, clock = { now }),
            settings = settingsStore,
            memory = testMemoryStore(settingsStore, { now }),
            cache = nodeData,
            workers = workers,
            gateway = nodeGateway,
            directorGateway = kimiGateway,
            chat = chatStore,
            clock = { now },
            cancelConfirmation = cancelConfirmation,
        )
    }

    @Test
    fun allowlistSpecsContainOnlyNativeSafeToolsAndRejectUnknownTools() = runTest {
        val names = tools.specs().map { it.name }
        assertEquals(tools.toolNames, names.toSet())
        assertEquals(7, names.size)
        assertEquals(
            setOf("todo", "web", "project", "agent", "task", "memory", "schedule"),
            names.toSet(),
        )
        for (forbidden in listOf(
            "bash", "shell", "eval", "exec", "read_file", "write_file", "device", "camera",
            "document_list", "document_read", "document_write", "document_edit",
        )) {
            assertFalse("Forbidden tool $forbidden must not exist", forbidden in names)
        }
        for (spec in tools.specs()) {
            assertEquals("object", spec.parameters["type"]!!.jsonPrimitive.content)
            assertNotNull(spec.parameters["properties"])
        }

        assertEquals("unknown_tool", errorCode(tools.execute(ModelToolCall("c1", "bash", """{"cmd":"ls"}"""), "assistant:1")))
        assertNotNull(tools.specs().first { it.name == "web" }.parameters["properties"]!!.jsonObject["need_content"])
        assertEquals("invalid_arguments", errorCode(tools.execute(ModelToolCall("c2", "todo", "[]"), "assistant:1")))
        val badAction = tools.execute(ModelToolCall("c3", "todo", """{"action":"explode"}"""), "assistant:1")
        assertEquals("invalid_arguments", errorCode(badAction)); val badActionMessage = parseObject(badAction)["error"]!!.jsonObject["message"]!!.jsonPrimitive.content
        assertTrue("allowed actions listed", badActionMessage.contains("list, add, update, delete"))
    }

    @Test
    fun todoToolSharesPersistentStoreAndRejectsDocumentTools() = runTest {
        val added = tools.execute(ModelToolCall("c1", "todo", """{"action":"add","text":"Ship feature"}"""), "assistant:1")
        val todoId = parseObject(added)["todo"]!!.jsonObject["id"]!!.jsonPrimitive.content
        val list = tools.execute(ModelToolCall("c2", "todo", """{"action":"list"}"""), "assistant:1")
        assertEquals(1, parseObject(list)["todos"]!!.jsonArray.size)
        val done = tools.execute(
            ModelToolCall("c3", "todo", """{"action":"update","id":"$todoId","done":true}"""),
            "assistant:1",
        )
        assertTrue(parseObject(done)["todo"]!!.jsonObject["done"]!!.jsonPrimitive.booleanOrNull == true)
        val deleted = tools.execute(
            ModelToolCall("c4", "todo", """{"action":"delete","id":"$todoId"}"""),
            "assistant:1",
        )
        assertTrue(parseObject(deleted)["deleted"]!!.jsonPrimitive.booleanOrNull == true)
        assertEquals(0, todoDao.getAll().size)

        val removed = tools.execute(ModelToolCall("removed-doc", "document_write", "{}"), "assistant:1")
        assertEquals("unknown_tool", errorCode(removed))
        assertTrue("removed document tools must not write local data", documentDao.getAll().isEmpty())
    }

    @Test
    fun webToolsRequireSavedKeyUseKimiGatewayAndRejectUnsafeUrls() = runTest {
        val missing = tools.execute(
            ModelToolCall("w1", "web", """{"action":"search","query":"compose"}"""),
            "assistant:1",
        )
        assertEquals("missing_api_key", errorCode(missing))
        assertTrue(kimiGateway.searchCalls.isEmpty())

        settingsStore.saveApiKey("secret-key")

        val searchDefault = tools.execute(
            ModelToolCall("w2", "web", """{"action":"search","query":"compose"}"""),
            "assistant:1",
        )
        assertTrue(searchDefault.contains("search_results"))
        assertEquals("secret-key", kimiGateway.lastKey)
        assertEquals(Triple("compose", 5, false), kimiGateway.searchCalls[0])

        val search = tools.execute(
            ModelToolCall(
                "w2b",
                "web",
                """{"action":"search","query":"compose","count":3,"need_content":true}""",
            ),
            "assistant:1",
        )
        assertTrue(search.contains("search_results"))
        assertEquals(Triple("compose", 3, true), kimiGateway.searchCalls[1])

        val badCount = tools.execute(
            ModelToolCall("w2c", "web", """{"action":"search","query":"compose","count":7}"""),
            "assistant:1",
        )
        assertEquals("invalid_arguments", errorCode(badCount))
        assertEquals(2, kimiGateway.searchCalls.size)

        val fetch = tools.execute(
            ModelToolCall("w3", "web", """{"action":"fetch","url":"https://example.com/page"}"""),
            "assistant:1",
        )
        assertTrue(fetch.contains("page-content"))
        assertEquals("https://example.com/page", kimiGateway.fetchCalls.single())

        val oldFetch = tools.execute(
            ModelToolCall("w3b", "web", """{"action":"fetch","url":"https://example.com/page","query":"x"}"""),
            "assistant:1",
        )
        assertEquals("invalid_arguments", errorCode(oldFetch))

        val badScheme = tools.execute(
            ModelToolCall("w4", "web", """{"action":"fetch","url":"file:///etc/passwd"}"""),
            "assistant:1",
        )
        assertEquals("invalid_arguments", errorCode(badScheme))
        assertEquals(1, kimiGateway.fetchCalls.size)
    }

    @Test
    fun webToolsUseSelectedProviderAndRequireItsOwnKey() = runTest {
        settingsStore.saveApiKey("kimi-key", ProviderCatalog.KIMI_CODE)
        settingsStore.saveApiKey("opencode-key", ProviderCatalog.OPENCODE_GO)
        settingsStore.saveAgentSettings(
            AgentSettings(
                providerId = ProviderCatalog.OPENCODE_GO,
                modelId = ProviderCatalog.OPENCODE_GO_MODEL,
                effort = "high",
                contextThresholdPercent = 50,
            ),
        )
        val search = tools.execute(
            ModelToolCall("w-oc", "web", """{"action":"search","query":"compose"}"""),
            "assistant:1",
        )
        assertTrue(search.contains("search_results"))
        assertEquals(ProviderCatalog.OPENCODE_GO, kimiGateway.lastProviderId)
        assertEquals("opencode-key", kimiGateway.lastKey)

        tools.execute(
            ModelToolCall("f-oc", "web", """{"action":"fetch","url":"https://example.com/page"}"""),
            "assistant:1",
        )
        assertEquals(ProviderCatalog.OPENCODE_GO, kimiGateway.lastProviderId)
        assertEquals("opencode-key", kimiGateway.lastKey)

        settingsStore.clearApiKey(ProviderCatalog.OPENCODE_GO)
        val missing = tools.execute(
            ModelToolCall("w-oc-missing", "web", """{"action":"search","query":"compose"}"""),
            "assistant:1",
        )
        assertEquals("missing_api_key", errorCode(missing))
        assertEquals(1, kimiGateway.searchCalls.size)
    }

    @Test
    fun nodeToolsValidateArgumentsAndDelegateTaskReusesPersistentRequestId() = runTest {
        nodeGateway.projects = listOf(ProjectInfo("p1", "App", "/work", 2))
        nodeGateway.agents = app.collab.fakeNodeAgents()
        val idleWorker = WorkerSummary(
            id = "w1",
            name = "Builder",
            projectId = "p1",
            projectName = "App",
            profileId = "prof-1",
            profileName = "Builder",
            modelAlias = "kimi",
            modelName = "Kimi",
            effort = "high",
            status = "idle",
            turn = 2,
            elapsedMs = 3000,
            usage = app.collab.model.WorkerUsage(
                contextTokens = 1000,
                contextWindow = 100000,
                requests = 2,
                inputTokens = 800,
                outputTokens = 100,
            ),
            counts = app.collab.model.WorkerCounts(changedFiles = 2, testEvidence = 1),
        )
        nodeGateway.workers = listOf(idleWorker)
        workers.replaceAuthoritative("node-1", listOf(idleWorker))

        val projects = tools.execute(ModelToolCall("p1", "project", """{"action":"list"}"""), "assistant:1")
        val projectJson = parseObject(projects)["projects"]!!.jsonArray[0].jsonObject
        assertEquals("App", projectJson["name"]!!.jsonPrimitive.content)
        assertEquals("/work", projectJson["root"]!!.jsonPrimitive.content)
        assertEquals(2, projectJson["activeWorkers"]!!.jsonPrimitive.intOrNull)
        assertEquals("project list must use its own route", 1, nodeGateway.projectListCalls)

        val read = tools.execute(
            ModelToolCall(
                "p2",
                "project",
                """{"action":"read","projectId":"p1","path":"README.md","offset":5,"limit":99999}""",
            ),
            "assistant:1",
        )
        assertNotNull(parseObject(read))
        assertEquals("projectRead:node-1:README.md", nodeGateway.calls.last())
        assertEquals(2000, nodeGateway.projectReadCalls.single().limit)

        val profiles = tools.execute(
            ModelToolCall("p3", "agent", """{"action":"list"}"""),
            "assistant:1",
        )
        val profileRows = parseObject(profiles)["agents"]!!.jsonArray.map { it.jsonObject }
        assertEquals(listOf("small", "good", "slow"), profileRows.map { it["tier"]!!.jsonPrimitive.content })
        assertEquals(listOf("builtin", "builtin", "builtin"), profileRows.map { it["executor"]!!.jsonPrimitive.content })
        val profileJson = profileRows.first()
        assertEquals("Small Worker", profileJson["profileName"]!!.jsonPrimitive.content)
        assertEquals("small", profileJson["profileId"]!!.jsonPrimitive.content)
        assertEquals("DeepSeek V4.1 Flash", profileJson["modelName"]!!.jsonPrimitive.content)
        assertEquals("opencode-go", profileJson["provider"]!!.jsonPrimitive.content)
        assertEquals("low", profileJson["effort"]!!.jsonPrimitive.content)
        assertEquals("", profileJson["role"]!!.jsonPrimitive.content)
        assertTrue(profileJson["configured"]!!.jsonPrimitive.booleanOrNull == true)
        assertTrue(nodeData.agents.any { it.id == "small" })

        val delegateCall = ModelToolCall(
            "call_delegate",
            "task",
            """{"action":"start","projectId":"p1","tier":"small","name":"Build the app","brief":"Build the app"}""",
        )
        val missingProject = tools.execute(
            ModelToolCall(
                "call_missing_project",
                "task",
                """{"action":"start","tier":"small","name":"Build the app","brief":"Build the app"}""",
            ),
            "assistant:prompt-1:1",
        )
        assertEquals("invalid_arguments", errorCode(missingProject))
        val missingTier = tools.execute(
            ModelToolCall(
                "call_missing_tier",
                "task",
                """{"action":"start","projectId":"p1","name":"Build the app","brief":"Build the app"}""",
            ),
            "assistant:prompt-1:1",
        )
        assertEquals("invalid_arguments", errorCode(missingTier))

        val first = tools.execute(delegateCall, "assistant:prompt-1:1")
        val second = tools.execute(delegateCall, "assistant:prompt-1:1")
        val firstWorker = parseObject(first)
        val secondWorker = parseObject(second)
        assertEquals(firstWorker["id"], secondWorker["id"])
        val createCalls = nodeGateway.calls.filter { it.startsWith("createWorker:") }
        assertEquals("Identical active brief is deduplicated before create", 1, createCalls.size)
        val requestIdFromCall = createCalls[0].split(":")[1]
        val createRequest = nodeGateway.workerCreateRequests.last()
        assertEquals(WorkerCreateRequest(requestIdFromCall, "p1", "small", "Build the app", "Build the app"), createRequest)
        val delegated = workers.get(firstWorker["id"]!!.jsonPrimitive.content)
        assertNotNull(delegated)
        assertTrue(
            "create/mutation must track its active worker id",
            nodeData.trackedActiveWorkers?.workerIds?.contains(firstWorker["id"]!!.jsonPrimitive.content) == true,
        )
        assertEquals(1, workers.snapshot().count { it.id == firstWorker["id"]!!.jsonPrimitive.content })
        val card = timelineDao.getById(ChatStore.workerCardId(firstWorker["id"]!!.jsonPrimitive.content))
        assertNotNull("task creates a quiet task card", card)
        assertEquals("task", card!!.role)
        assertEquals("", card.content)

        val status = tools.execute(
            ModelToolCall("t1", "task", """{"action":"status","workerId":"w1"}"""),
            "assistant:1",
        )
        val statusObj = parseObject(status)
        assertEquals("w1", statusObj["id"]!!.jsonPrimitive.content)
        assertEquals("idle", statusObj["status"]!!.jsonPrimitive.content)
        assertEquals(2, statusObj["counts"]!!.jsonObject["changedFiles"]!!.jsonPrimitive.intOrNull)
        assertFalse("summary-only response has no result", statusObj.containsKey("result"))
        assertFalse("summary-only response has no brief", statusObj.containsKey("brief"))
        val removedResult = tools.execute(ModelToolCall("t2", "task_result", """{"workerId":"w1"}"""), "assistant:1")
        assertEquals("unknown_tool", errorCode(removedResult))

        val steerCall = ModelToolCall(
            "t3",
            "task",
            """{"action":"steer","workerId":"w1","message":"Focus on tests"}""",
        )
        tools.execute(steerCall, "assistant:prompt-1:2")
        tools.execute(steerCall, "assistant:prompt-1:2")
        val steerCalls = nodeGateway.calls.filter { it.startsWith("steerWorker:") }
        assertEquals(2, steerCalls.size)
        val otherSteerCall = ModelToolCall(
            "t4",
            "task",
            """{"action":"steer","workerId":"w1","message":"Other"}""",
        )
        tools.execute(otherSteerCall, "assistant:prompt-1:2")
        val steerRequestIds = nodeGateway.calls.filter { it.startsWith("steerWorker:") }.map { it.split(":")[2] }
        assertEquals(steerRequestIds[0], steerRequestIds[1])
        assertTrue(steerRequestIds[0] != steerRequestIds[2])
        // Stale mutation result never overwrites newer summary state.
        assertEquals("idle", workers.get("w1")?.status)

        // Model-supplied extra arguments are rejected before the confirmation dialog.
        val extraArgCancel = tools.execute(
            ModelToolCall("t5bad", "task", """{"action":"cancel","workerId":"w1","confirm":true}"""),
            "assistant:prompt-1:3",
        )
        assertEquals("invalid_arguments", errorCode(extraArgCancel))
        assertTrue(nodeGateway.calls.none { it.startsWith("abortWorker:") })
        val cancelCall = ModelToolCall("t5", "task", """{"action":"cancel","workerId":"w1"}""")
        val firstCancel = async { tools.execute(cancelCall, "assistant:prompt-1:3") }
        val firstRequest = awaitPending(cancelConfirmation)
        assertEquals("w1", firstRequest.workerId)
        assertEquals("Builder", firstRequest.workerName)
        assertTrue("abort must not run before confirmation", nodeGateway.calls.none { it.startsWith("abortWorker:") })
        assertTrue(cancelConfirmation.confirm(firstRequest.id))
        assertEquals("w1", parseObject(firstCancel.await())["id"]!!.jsonPrimitive.content)
        assertEquals("idle", workers.get("w1")?.status)

        val secondCancel = async { tools.execute(cancelCall, "assistant:prompt-1:3") }
        val secondRequest = awaitPending(cancelConfirmation)
        assertTrue(cancelConfirmation.confirm(secondRequest.id))
        assertEquals("w1", parseObject(secondCancel.await())["id"]!!.jsonPrimitive.content)
        val cancelCalls = nodeGateway.calls.filter { it.startsWith("abortWorker:") }
        assertEquals(2, cancelCalls.size)
        assertEquals(cancelCalls[0].split(":")[2], cancelCalls[1].split(":")[2])

        val declineCountBefore = nodeGateway.calls.count { it.startsWith("abortWorker:") }
        val declinedJob = async {
            tools.execute(
                ModelToolCall("t6", "task", """{"action":"cancel","workerId":"w1"}"""),
                "assistant:prompt-1:3",
            )
        }
        val declinedRequest = awaitPending(cancelConfirmation)
        assertTrue(cancelConfirmation.decline(declinedRequest.id))
        assertEquals("user_declined", errorCode(declinedJob.await()))
        assertEquals(declineCountBefore, nodeGateway.calls.count { it.startsWith("abortWorker:") })
        assertEquals(null, cancelConfirmation.pending.value)

        val cancelScopeCall = launch {
            runCatching {
                tools.execute(
                    ModelToolCall("t7", "task", """{"action":"cancel","workerId":"w1"}"""),
                    "assistant:prompt-1:3",
                )
            }
        }
        val cancelledRequest = awaitPending(cancelConfirmation)
        assertNotNull(cancelledRequest.id)
        cancelScopeCall.cancel()
        cancelScopeCall.join()
        assertEquals(null, cancelConfirmation.pending.value)
        assertEquals(declineCountBefore, nodeGateway.calls.count { it.startsWith("abortWorker:") })
    }

    @Test
    fun taskStartRequiresNameAndPassesTrimmedTitleToCreateWorker() = runTest {
        nodeGateway.projects = listOf(ProjectInfo("p1", "App", "/work", 2))
        nodeGateway.agents = app.collab.fakeNodeAgents()
        val missing = tools.execute(
            ModelToolCall(
                "name-missing",
                "task",
                """{"action":"start","projectId":"p1","tier":"small","brief":"Build it"}""",
            ),
            "assistant:1",
        )
        assertEquals("invalid_name", errorCode(missing))
        val blank = tools.execute(
            ModelToolCall(
                "name-blank",
                "task",
                """{"action":"start","projectId":"p1","tier":"small","name":"   ","brief":"Build it"}""",
            ),
            "assistant:1",
        )
        assertEquals("invalid_name", errorCode(blank))
        val tooLong = tools.execute(
            ModelToolCall(
                "name-long",
                "task",
                """{"action":"start","projectId":"p1","tier":"small","name":"${"x".repeat(81)}","brief":"Build it"}""",
            ),
            "assistant:1",
        )
        assertEquals("invalid_name", errorCode(tooLong))
        assertTrue(nodeGateway.workerCreateRequests.isEmpty())
        assertTrue(nodeGateway.calls.none { it.startsWith("createWorker:") })

        val valid = tools.execute(
            ModelToolCall(
                "name-ok",
                "task",
                """{"action":"start","projectId":"p1","tier":"small","name":"  Add login form validation  ","brief":"Build it"}""",
            ),
            "assistant:1",
        )
        val request = nodeGateway.workerCreateRequests.single()
        assertEquals("Add login form validation", request.title)
        assertEquals("Add login form validation", parseObject(valid)["title"]!!.jsonPrimitive.content)
    }

    @Test
    fun taskSpecDeclaresNameParameterWithDescription() {
        val spec = tools.specs().first { it.name == "task" }
        val properties = spec.parameters["properties"]!!.jsonObject
        val name = properties["name"]!!.jsonObject
        assertEquals("string", name["type"]!!.jsonPrimitive.content)
        assertTrue(name["description"]!!.jsonPrimitive.content.isNotBlank())
    }

    @Test
    fun unpairedNodeToolsReturnStructuredNotPairedErrors() = runTest {
        nodeData.paired = null
        val results = listOf(
            tools.execute(ModelToolCall("1", "project", """{"action":"list"}"""), "assistant:1"),
            tools.execute(ModelToolCall("2", "agent", """{"action":"list"}"""), "assistant:1"),
            tools.execute(
                ModelToolCall(
                    "3",
                    "task",
                    """{"action":"start","projectId":"p","tier":"small","name":"B","brief":"b"}""",
                ),
                "assistant:1",
            ),
            tools.execute(
                ModelToolCall("4", "task", """{"action":"status","workerId":"w"}"""),
                "assistant:1",
            ),
            tools.execute(
                ModelToolCall("5", "task", """{"action":"steer","workerId":"w","message":"m"}"""),
                "assistant:1",
            ),
            tools.execute(
                ModelToolCall("6", "task", """{"action":"cancel","workerId":"w"}"""),
                "assistant:1",
            ),
        )
        for (raw in results) {
            assertEquals("not_paired", errorCode(raw))
        }
        assertTrue(nodeGateway.calls.isEmpty())
    }

    private suspend fun awaitPending(
        confirmation: TaskCancelConfirmationCoordinator,
    ): PendingTaskCancelRequest = withTimeout(2_000) {
        while (confirmation.pending.value == null) delay(5)
        confirmation.pending.value!!
    }

    private fun parseObject(raw: String): JsonObject =
        app.collab.net.NodeJson.parseToJsonElement(raw) as JsonObject

    private fun errorCode(raw: String): String {
        val obj = parseObject(raw)
        return obj["error"]!!.jsonObject["code"]!!.jsonPrimitive.content
    }
}
