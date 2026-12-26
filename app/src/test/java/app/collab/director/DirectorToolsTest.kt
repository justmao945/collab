package app.collab.director

import app.collab.FakeDocumentDao
import app.collab.FakePendingPromptDao
import app.collab.FakeServerDataStore
import app.collab.FakeServerGateway
import app.collab.FakeSettingsDao
import app.collab.FakeTimelineDao
import app.collab.FakeTodoDao
import app.collab.FakeTriggerDao
import app.collab.InlineTestRunner
import app.collab.data.ChatStore
import app.collab.data.DocumentStore
import app.collab.data.SettingsStore
import app.collab.data.TodoStore
import app.collab.model.ChildProfile
import app.collab.model.KimiCompletion
import app.collab.model.KimiDelta
import app.collab.model.ModelToolCall
import app.collab.model.PairedServer
import app.collab.model.ProjectInfo
import app.collab.model.ToolSpec
import app.collab.model.WorkerSnapshot
import app.collab.net.KimiGateway
import app.collab.storage.JvmAesGcmCipher
import app.collab.storage.SecretBox
import javax.crypto.KeyGenerator
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonArray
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
    private lateinit var serverData: FakeServerDataStore
    private lateinit var serverGateway: FakeServerGateway
    private lateinit var kimiGateway: FakeKimiGateway
    private lateinit var chatStore: ChatStore
    private lateinit var documentStore: DocumentStore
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
        serverData = FakeServerDataStore(
            paired = PairedServer(
                origin = "http://collab.example:7443",
                serverName = "Test",
                deviceId = "device-1",
                token = "token-1",
                pairedAt = 1,
            ),
        )
        serverGateway = FakeServerGateway()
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
        documentStore = DocumentStore(documentDao, InlineTestRunner, clock = { now })
        cancelConfirmation = TaskCancelConfirmationCoordinator()
        tools = DirectorTools(
            todos = TodoStore(todoDao, clock = { now }),
            documents = documentStore,
            settings = settingsStore,
            cache = serverData,
            gateway = serverGateway,
            kimi = kimiGateway,
            chat = chatStore,
            clock = { now },
            cancelConfirmation = cancelConfirmation,
        )
    }

    @Test
    fun allowlistSpecsContainOnlyNativeSafeToolsAndRejectUnknownTools() = runTest {
        val names = tools.specs().map { it.name }
        assertEquals(tools.toolNames, names.toSet())
        assertEquals(15, names.size)
        assertEquals(
            setOf(
                "todo",
                "web_search",
                "fetch",
                "document_list",
                "document_read",
                "document_write",
                "document_edit",
                "project_list",
                "project_read",
                "worker_profile_list",
                "delegate_task",
                "task_status",
                "task_result",
                "task_steer",
                "task_cancel",
            ),
            names.toSet(),
        )
        for (forbidden in listOf("bash", "shell", "eval", "exec", "read_file", "write_file", "device", "camera")) {
            assertFalse("Forbidden tool $forbidden must not exist", forbidden in names)
        }
        for (spec in tools.specs()) {
            assertEquals("object", spec.parameters["type"]!!.jsonPrimitive.content)
            assertNotNull(spec.parameters["properties"])
        }

        val unknown = tools.execute(ModelToolCall("c1", "bash", """{"cmd":"ls"}"""), "assistant:1")
        assertEquals("unknown_tool", errorCode(unknown))
        val oldFetchAlias = tools.execute(
            ModelToolCall("c-old", "web_fetch", """{"url":"https://example.com"}"""),
            "assistant:1",
        )
        assertEquals("web_fetch has no alias", "unknown_tool", errorCode(oldFetchAlias))
        val searchSchema = tools.specs().first { it.name == "web_search" }.parameters
        assertNotNull(searchSchema["properties"]!!.jsonObject["need_content"])
        val invalid = tools.execute(ModelToolCall("c2", "todo", "[]"), "assistant:1")
        assertEquals("invalid_arguments", errorCode(invalid))
        val badAction = tools.execute(ModelToolCall("c3", "todo", """{"action":"explode"}"""), "assistant:1")
        assertEquals("invalid_arguments", errorCode(badAction))
    }

    @Test
    fun todoAndDocumentToolsSharePersistentStoreWithVersionConflictProtection() = runTest {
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

        val created = tools.execute(
            ModelToolCall("d1", "document_write", """{"title":"Design","content":"line1\nline2"}"""),
            "assistant:1",
        )
        val document = parseObject(created)["document"]!!.jsonObject
        val docId = document["id"]!!.jsonPrimitive.content
        assertEquals(1, document["version"]!!.jsonPrimitive.intOrNull)
        assertEquals(1, documentDao.getVersions(docId).size)

        val read = tools.execute(
            ModelToolCall("d2", "document_read", """{"id":"$docId","offset":0,"limit":5}"""),
            "assistant:1",
        )
        assertEquals("line1", parseObject(read)["content"]!!.jsonPrimitive.content)
        assertTrue(parseObject(read)["truncated"]!!.jsonPrimitive.booleanOrNull == true)

        val edited = tools.execute(
            ModelToolCall(
                "d3",
                "document_edit",
                """{"id":"$docId","expectedVersion":1,"find":"line2","replace":"line3"}""",
            ),
            "assistant:1",
        )
        assertEquals(2, parseObject(edited)["document"]!!.jsonObject["version"]!!.jsonPrimitive.intOrNull)
        assertEquals("line1\nline3", documentDao.getById(docId)!!.content)
        assertEquals(listOf(2, 1), documentDao.getVersions(docId).map { it.version })

        val conflict = tools.execute(
            ModelToolCall(
                "d4",
                "document_write",
                """{"id":"$docId","content":"overwrite","expectedVersion":1}""",
            ),
            "assistant:1",
        )
        assertEquals("version_conflict", errorCode(conflict))
        assertEquals(2, parseObject(conflict)["error"]!!.jsonObject["currentVersion"]!!.jsonPrimitive.intOrNull)
        assertEquals("line1\nline3", documentDao.getById(docId)!!.content)

        val listed = tools.execute(ModelToolCall("d5", "document_list", "{}"), "assistant:1")
        assertEquals(1, parseObject(listed)["documents"]!!.jsonArray.size)
    }

    @Test
    fun documentEditRejectsMultipleMatchesUnlessReplaceAllIsTrue() = runTest {
        val created = tools.execute(
            ModelToolCall("d1", "document_write", """{"title":"Repeat","content":"foo one foo two"}"""),
            "assistant:1",
        )
        val docId = parseObject(created)["document"]!!.jsonObject["id"]!!.jsonPrimitive.content

        val ambiguous = tools.execute(
            ModelToolCall(
                "d2",
                "document_edit",
                """{"id":"$docId","expectedVersion":1,"find":"foo","replace":"bar"}""",
            ),
            "assistant:1",
        )
        assertEquals("multiple_matches", errorCode(ambiguous))
        assertEquals(2, parseObject(ambiguous)["error"]!!.jsonObject["matches"]!!.jsonPrimitive.intOrNull)
        val unchanged = documentStore.get(docId)!!
        assertEquals(1, unchanged.version)
        assertEquals("foo one foo two", unchanged.content)

        val replacedAll = tools.execute(
            ModelToolCall(
                "d3",
                "document_edit",
                """{"id":"$docId","expectedVersion":1,"find":"foo","replace":"bar","replaceAll":true}""",
            ),
            "assistant:1",
        )
        assertEquals(2, parseObject(replacedAll)["replacements"]!!.jsonPrimitive.intOrNull)
        assertEquals(2, parseObject(replacedAll)["document"]!!.jsonObject["version"]!!.jsonPrimitive.intOrNull)
        assertEquals("bar one bar two", documentStore.get(docId)!!.content)

        val single = tools.execute(
            ModelToolCall(
                "d4",
                "document_edit",
                """{"id":"$docId","expectedVersion":2,"find":"one","replace":"1"}""",
            ),
            "assistant:1",
        )
        assertEquals(1, parseObject(single)["replacements"]!!.jsonPrimitive.intOrNull)
        val conflict = tools.execute(
            ModelToolCall(
                "d5",
                "document_edit",
                """{"id":"$docId","expectedVersion":1,"find":"bar","replace":"x"}""",
            ),
            "assistant:1",
        )
        assertEquals("version_conflict", errorCode(conflict))
        assertEquals("bar 1 bar two", documentStore.get(docId)!!.content)
    }

    @Test
    fun webToolsRequireSavedKeyUseKimiGatewayAndRejectUnsafeUrls() = runTest {
        val missing = tools.execute(
            ModelToolCall("w1", "web_search", """{"query":"compose"}"""),
            "assistant:1",
        )
        assertEquals("missing_api_key", errorCode(missing))
        assertTrue(kimiGateway.searchCalls.isEmpty())

        settingsStore.saveApiKey("secret-key")

        val searchDefault = tools.execute(
            ModelToolCall("w2", "web_search", """{"query":"compose"}"""),
            "assistant:1",
        )
        assertTrue(searchDefault.contains("search_results"))
        assertEquals("secret-key", kimiGateway.lastKey)
        assertEquals(Triple("compose", 5, false), kimiGateway.searchCalls[0])

        val search = tools.execute(
            ModelToolCall("w2b", "web_search", """{"query":"compose","count":3,"need_content":true}"""),
            "assistant:1",
        )
        assertTrue(search.contains("search_results"))
        assertEquals(Triple("compose", 3, true), kimiGateway.searchCalls[1])

        val badCount = tools.execute(
            ModelToolCall("w2c", "web_search", """{"query":"compose","count":7}"""),
            "assistant:1",
        )
        assertEquals("invalid_arguments", errorCode(badCount))
        assertEquals(2, kimiGateway.searchCalls.size)

        val fetch = tools.execute(
            ModelToolCall("w3", "fetch", """{"url":"https://example.com/page"}"""),
            "assistant:1",
        )
        assertTrue(fetch.contains("page-content"))
        assertEquals("https://example.com/page", kimiGateway.fetchCalls.single())

        val oldFetch = tools.execute(
            ModelToolCall("w3b", "web_fetch", """{"url":"https://example.com/page"}"""),
            "assistant:1",
        )
        assertEquals("unknown_tool", errorCode(oldFetch))

        val badScheme = tools.execute(
            ModelToolCall("w4", "fetch", """{"url":"file:///etc/passwd"}"""),
            "assistant:1",
        )
        assertEquals("invalid_arguments", errorCode(badScheme))
        assertEquals(1, kimiGateway.fetchCalls.size)
    }

    @Test
    fun serverToolsValidateArgumentsAndDelegateTaskReusesPersistentRequestId() = runTest {
        serverGateway.projects = listOf(ProjectInfo("p1", "App", true))
        serverGateway.profiles = listOf(
            ChildProfile(id = "prof-1", name = "Builder", modelAlias = "kimi"),
        )
        serverGateway.workers = listOf(
            WorkerSnapshot(
                id = "w1",
                projectId = "p1",
                profileId = "prof-1",
                name = "Builder",
                brief = "Build the app",
                status = "idle",
                result = "All green",
                changedPaths = listOf("a.kt"),
                testEvidence = listOf("unit"),
            ),
        )

        val projects = tools.execute(ModelToolCall("p1", "project_list", "{}"), "assistant:1")
        assertEquals("App", parseObject(projects)["projects"]!!.jsonArray[0].jsonObject["name"]!!.jsonPrimitive.content)
        assertEquals(listOf(ProjectInfo("p1", "App", true)), serverData.projects)

        val read = tools.execute(
            ModelToolCall(
                "p2",
                "project_read",
                """{"projectId":"p1","path":"README.md","offset":5,"limit":99999}""",
            ),
            "assistant:1",
        )
        assertNotNull(parseObject(read))
        assertEquals("readProject:p1:README.md:5:2000", serverGateway.calls.last())

        val profiles = tools.execute(ModelToolCall("p3", "worker_profile_list", "{}"), "assistant:1")
        assertEquals(1, parseObject(profiles)["profiles"]!!.jsonArray.size)
        assertEquals("Builder", serverData.profiles.single().name)

        val delegateCall = ModelToolCall(
            "call_delegate",
            "delegate_task",
            """{"projectId":"p1","profileId":"prof-1","modelAlias":"kimi","effort":"high","brief":"Build the app"}""",
        )
        val missingProject = tools.execute(
            ModelToolCall(
                "call_missing_project",
                "delegate_task",
                """{"profileId":"prof-1","brief":"Build the app"}""",
            ),
            "assistant:prompt-1:1",
        )
        assertEquals("invalid_arguments", errorCode(missingProject))
        val missingProfile = tools.execute(
            ModelToolCall(
                "call_missing_profile",
                "delegate_task",
                """{"projectId":"p1","brief":"Build the app"}""",
            ),
            "assistant:prompt-1:1",
        )
        assertEquals("invalid_arguments", errorCode(missingProfile))

        val first = tools.execute(delegateCall, "assistant:prompt-1:1")
        val second = tools.execute(delegateCall, "assistant:prompt-1:1")
        val firstWorker = parseObject(first)
        val secondWorker = parseObject(second)
        assertEquals(firstWorker["id"], secondWorker["id"])
        val createCalls = serverGateway.calls.filter { it.startsWith("createWorker:") }
        assertEquals(2, createCalls.size)
        val firstRequestId = firstWorker["id"]!!.jsonPrimitive.content
        assertNotNull(firstRequestId)
        val requestIdFromCall = createCalls[0].split(":")[1]
        val requestIdFromSecondCall = createCalls[1].split(":")[1]
        assertEquals("Retrying the same tool call must reuse the persisted requestId", requestIdFromCall, requestIdFromSecondCall)
        assertEquals(requestIdFromCall, requestIdFromSecondCall)
        assertEquals(1, serverData.workers.count { it.id == firstWorker["id"]!!.jsonPrimitive.content })
        val card = timelineDao.getById(ChatStore.workerCardId(firstWorker["id"]!!.jsonPrimitive.content))
        assertNotNull("delegate_task creates a quiet task card", card)
        assertEquals("task", card!!.role)

        val status = tools.execute(ModelToolCall("t1", "task_status", """{"workerId":"w1"}"""), "assistant:1")
        assertEquals("w1", parseObject(status)["id"]!!.jsonPrimitive.content)
        val result = tools.execute(ModelToolCall("t2", "task_result", """{"workerId":"w1"}"""), "assistant:1")
        val resultObj = parseObject(result)
        assertEquals("All green", resultObj["result"]!!.jsonPrimitive.content)
        assertEquals("a.kt", resultObj["changedPaths"]!!.jsonArray[0].jsonPrimitive.content)
        assertEquals("unit", resultObj["testEvidence"]!!.jsonArray[0].jsonPrimitive.content)
        assertEquals("", resultObj["error"]!!.jsonPrimitive.content)

        val steerCall = ModelToolCall("t3", "task_steer", """{"workerId":"w1","message":"Focus on tests"}""")
        tools.execute(steerCall, "assistant:prompt-1:2")
        tools.execute(steerCall, "assistant:prompt-1:2")
        val steerCalls = serverGateway.calls.filter { it.startsWith("steerWorker:") }
        assertEquals(2, steerCalls.size)
        val otherSteerCall = ModelToolCall("t4", "task_steer", """{"workerId":"w1","message":"Other"}""")
        tools.execute(otherSteerCall, "assistant:prompt-1:2")
        val steerRequestIds = serverGateway.calls.filter { it.startsWith("steerWorker:") }.map { it.split(":")[2] }
        assertEquals(steerRequestIds[0], steerRequestIds[1])
        assertTrue(steerRequestIds[0] != steerRequestIds[2])

        // Model-supplied booleans cannot bypass the confirmation dialog.
        val cancelCall = ModelToolCall("t5", "task_cancel", """{"workerId":"w1","confirm":true}""")
        val firstCancel = async { tools.execute(cancelCall, "assistant:prompt-1:3") }
        val firstRequest = awaitPending(cancelConfirmation)
        assertEquals("w1", firstRequest.workerId)
        assertEquals("Builder", firstRequest.workerName)
        assertEquals("Build the app", firstRequest.workerBrief)
        assertTrue("abort must not run before confirmation", serverGateway.calls.none { it.startsWith("abortWorker:") })
        assertTrue(cancelConfirmation.confirm(firstRequest.id))
        // Cache returned is authoritative (never overwritten by a mutation HTTP snapshot).
        assertEquals("w1", parseObject(firstCancel.await())["id"]!!.jsonPrimitive.content)

        val secondCancel = async { tools.execute(cancelCall, "assistant:prompt-1:3") }
        val secondRequest = awaitPending(cancelConfirmation)
        assertTrue(cancelConfirmation.confirm(secondRequest.id))
        assertEquals("w1", parseObject(secondCancel.await())["id"]!!.jsonPrimitive.content)
        val cancelCalls = serverGateway.calls.filter { it.startsWith("abortWorker:") }
        assertEquals(2, cancelCalls.size)
        assertEquals(cancelCalls[0].split(":")[2], cancelCalls[1].split(":")[2])

        // Declining returns a tool result with no abort side effect.
        val declineCountBefore = serverGateway.calls.count { it.startsWith("abortWorker:") }
        val declinedJob = async {
            tools.execute(
                ModelToolCall("t6", "task_cancel", """{"workerId":"w1"}"""),
                "assistant:prompt-1:3",
            )
        }
        val declinedRequest = awaitPending(cancelConfirmation)
        assertTrue(cancelConfirmation.decline(declinedRequest.id))
        assertEquals("user_declined", errorCode(declinedJob.await()))
        assertEquals(declineCountBefore, serverGateway.calls.count { it.startsWith("abortWorker:") })
        assertEquals(null, cancelConfirmation.pending.value)

        // Cancelling the waiting tool coroutine leaves no abort side effect and clears the dialog.
        val cancelScopeCall = launch {
            runCatching {
                tools.execute(ModelToolCall("t7", "task_cancel", """{"workerId":"w1"}"""), "assistant:prompt-1:3")
            }
        }
        val cancelledRequest = awaitPending(cancelConfirmation)
        assertNotNull(cancelledRequest.id)
        cancelScopeCall.cancel()
        cancelScopeCall.join()
        assertEquals(null, cancelConfirmation.pending.value)
        assertEquals(declineCountBefore, serverGateway.calls.count { it.startsWith("abortWorker:") })
    }

    @Test
    fun staleMutationResponsesNeverOverwriteNewerCachedWorkerAndTriggerCatchUp() = runTest {
        val idle = WorkerSnapshot(
            id = "w1",
            projectId = "p1",
            profileId = "prof-1",
            name = "Builder",
            brief = "Build it",
            status = "idle",
            turn = 1,
            createdAt = 1000,
            updatedAt = 2000,
            result = "All green",
        )
        serverData.workers += idle
        serverGateway.workers = listOf(idle)
        // Delayed/idempotent mutation response replays a stale queued snapshot for the same worker.
        val staleQueued = WorkerSnapshot(
            id = "w1",
            projectId = "p1",
            profileId = "prof-1",
            name = "Builder",
            brief = "Build it",
            status = "queued",
            turn = 0,
            createdAt = 1000,
            updatedAt = 1000,
        )
        serverGateway.createWorkerHandler = { staleQueued }
        serverGateway.steerHandler = { _, _, _ -> staleQueued }
        serverGateway.abortHandler = { _, _ -> staleQueued }
        settingsStore.saveApiKey("k")

        val delegate = tools.execute(
            ModelToolCall(
                "rep_1",
                "delegate_task",
                """{"projectId":"p1","profileId":"prof-1","brief":"Build it"}""",
            ),
            "assistant:1",
        )
        assertEquals("idle", parseObject(delegate)["status"]!!.jsonPrimitive.content)
        assertEquals("idle", serverData.getWorker("w1")?.status)
        assertEquals("All green", serverData.getWorker("w1")?.result)
        assertTrue(serverData.catchUpRequests >= 1)

        val beforeCatchUp = serverData.catchUpRequests
        val steer = tools.execute(
            ModelToolCall("t_steer", "task_steer", """{"workerId":"w1","message":"Focus"}"""),
            "assistant:1",
        )
        assertEquals("idle", parseObject(steer)["status"]!!.jsonPrimitive.content)
        assertEquals("idle", serverData.getWorker("w1")?.status)

        val cancelJob = async {
            tools.execute(
                ModelToolCall("t_cancel", "task_cancel", """{"workerId":"w1"}"""),
                "assistant:1",
            )
        }
        val pending = awaitPending(cancelConfirmation)
        assertTrue(cancelConfirmation.confirm(pending.id))
        val cancelled = cancelJob.await()
        assertEquals("idle", parseObject(cancelled)["status"]!!.jsonPrimitive.content)
        assertEquals("idle", serverData.getWorker("w1")?.status)
        assertTrue(serverData.catchUpRequests > beforeCatchUp)
    }

    private suspend fun awaitPending(
        confirmation: TaskCancelConfirmationCoordinator,
    ): PendingTaskCancelRequest = withTimeout(2_000) {
        while (confirmation.pending.value == null) delay(5)
        confirmation.pending.value!!
    }

    @Test
    fun unpairedServerToolsReturnStructuredNotPairedErrors() = runTest {
        serverData.paired = null
        val results = listOf(
            tools.execute(ModelToolCall("1", "project_list", "{}"), "assistant:1"),
            tools.execute(ModelToolCall("2", "worker_profile_list", "{}"), "assistant:1"),
            tools.execute(
                ModelToolCall("3", "delegate_task", """{"projectId":"p","profileId":"x","brief":"b"}"""),
                "assistant:1",
            ),
            tools.execute(ModelToolCall("4", "task_status", """{"workerId":"w"}"""), "assistant:1"),
            tools.execute(ModelToolCall("5", "task_steer", """{"workerId":"w","message":"m"}"""), "assistant:1"),
            tools.execute(ModelToolCall("6", "task_cancel", """{"workerId":"w"}"""), "assistant:1"),
        )
        for (raw in results) {
            assertEquals("not_paired", errorCode(raw))
        }
        assertTrue(serverGateway.calls.isEmpty())
    }

    private fun parseObject(raw: String): JsonObject =
        app.collab.net.SyncPayloadParser.json.parseToJsonElement(raw) as JsonObject

    private fun errorCode(raw: String): String {
        val obj = parseObject(raw)
        return obj["error"]!!.jsonObject["code"]!!.jsonPrimitive.content
    }
}

private class FakeKimiGateway : KimiGateway {
    val searchCalls = mutableListOf<Triple<String, Int, Boolean>>()
    val fetchCalls = mutableListOf<String>()
    var lastKey: String? = null
    var searchResult = """{"search_results":[{"title":"Compose"}]}"""
    var fetchResult = """{"url":"https://example.com/page","content":"page-content"}"""

    override suspend fun streamChat(
        apiKey: String,
        messages: JsonArray,
        tools: List<ToolSpec>,
        reasoningEffort: String,
        onDelta: (KimiDelta) -> Unit,
    ): KimiCompletion = throw UnsupportedOperationException("Not used by tool tests")

    override suspend fun webSearch(
        apiKey: String,
        query: String,
        count: Int,
        needContent: Boolean,
    ): String {
        lastKey = apiKey
        searchCalls += Triple(query, count, needContent)
        return searchResult
    }

    override suspend fun fetch(apiKey: String, url: String): String {
        lastKey = apiKey
        fetchCalls += url
        return fetchResult
    }

    override suspend fun testApiKey(apiKey: String) = Unit
}
