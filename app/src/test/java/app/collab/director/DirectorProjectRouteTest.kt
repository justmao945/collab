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
import app.collab.model.ModelToolCall
import app.collab.model.ProjectGitResult
import app.collab.model.ProjectInfo
import app.collab.model.ProjectSearchMatch
import app.collab.model.ProjectSearchResult
import app.collab.net.NodeJson
import app.collab.storage.JvmAesGcmCipher
import app.collab.storage.SecretBox
import app.collab.testLanEndpoint
import app.collab.testPairedNode
import javax.crypto.KeyGenerator
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class DirectorProjectRouteTest {
    private val settings = SettingsStore(
        FakeSettingsDao(),
        SecretBox(JvmAesGcmCipher(KeyGenerator.getInstance("AES").apply { init(256) }.generateKey())),
    )
    private val nodeData = FakeNodeDataStore(
        paired = testPairedNode(
            nodeId = "node-1",
            nodeName = "Studio",
            deviceId = "device-1",
            token = "token-1",
        ).copy(key = TEST_CHANNEL_KEY, endpoints = listOf(testLanEndpoint("127.0.0.1", 7443))),
    )
    private val gateway = FakeNodeGateway().apply {
        projects = listOf(ProjectInfo("p1", "App", "/work/p1", 0))
    }
    private val chat = ChatStore(FakeTimelineDao(), FakePendingPromptDao(), FakeTriggerDao(), InlineTestRunner) {
        1_000L
    }
    private val tools = DirectorTools(
        todos = TodoStore(FakeTodoDao()) { 1_000L },
        settings = settings,
        memory = testMemoryStore(settings, { 1_000L }),
        cache = nodeData,
        workers = WorkerSummaryStore(),
        gateway = gateway,
        directorGateway = FakeKimiGateway(),
        chat = chat,
        clock = { 1_000L },
    )

    init {
        runBlocking { settings.saveApiKey("test-key") }
    }

    private suspend fun call(args: String, id: String = "call"): JsonObject =
        NodeJson.parseToJsonElement(
            tools.execute(ModelToolCall(id, "project", args), "assistant:1"),
        ) as JsonObject

    private fun errorCode(obj: JsonObject): String =
        obj["error"]!!.jsonObject["code"]!!.jsonPrimitive.content

    @Test
    fun eachProjectActionCallsItsDistinctGatewayRoute() = runBlocking {
        val listed = call("""{"action":"list"}""", "list")
        assertEquals("p1", listed["projects"]!!.jsonArray.single().jsonObject["id"]!!.jsonPrimitive.content)
        assertEquals(1, gateway.projectListCalls)

        gateway.projectReadResult = JsonObject(
            mapOf(
                "path" to kotlinx.serialization.json.JsonPrimitive("src/A.kt"),
                "content" to kotlinx.serialization.json.JsonPrimitive("fun a() = 1"),
            ),
        )
        val read = call(
            """{"action":"read","nodeId":"node-1","projectId":"p1","path":"src/A.kt","offset":5,"limit":50}""",
            "read",
        )
        assertEquals("src/A.kt", read["path"]!!.jsonPrimitive.content)
        val readRequest = gateway.projectReadCalls.single()
        assertEquals("p1", readRequest.projectId)
        assertEquals("node-1", readRequest.nodeId)
        assertEquals("src/A.kt", readRequest.path)
        assertEquals(5, readRequest.offset)
        assertEquals(50, readRequest.limit)

        gateway.projectSearchResult = ProjectSearchResult(
            matches = listOf(ProjectSearchMatch(path = "src/B.kt", line = 2, preview = "hello")),
            truncated = false,
        )
        val searched = call(
            """{"action":"search","nodeId":"node-1","projectId":"p1","query":"hello","glob":"*.kt","maxResults":7}""",
            "search",
        )
        assertEquals("src/B.kt", searched["matches"]!!.jsonArray.single().jsonObject["path"]!!.jsonPrimitive.content)
        val searchRequest = gateway.projectSearchCalls.single()
        assertEquals("hello", searchRequest.query)
        assertEquals("*.kt", searchRequest.glob)
        assertEquals(7, searchRequest.maxResults)
        assertTrue("search must not call grep", gateway.projectGrepCalls.isEmpty())

        gateway.projectGrepResult = ProjectSearchResult(
            matches = listOf(ProjectSearchMatch(path = "src/C.kt", line = 4, preview = "fun hello")),
            truncated = true,
        )
        val grepped = call(
            """{"action":"grep","nodeId":"node-1","projectId":"p1","query":"fun\\s+hello","glob":"*.kt","maxResults":9}""",
            "grep",
        )
        assertTrue(grepped["truncated"]!!.jsonPrimitive.content.toBoolean())
        val grepRequest = gateway.projectGrepCalls.single()
        assertEquals("fun\\s+hello", grepRequest.query)
        assertEquals(9, grepRequest.maxResults)
        assertEquals(1, gateway.projectSearchCalls.size)

        gateway.projectGlobResult = ProjectSearchResult(
            matches = listOf(ProjectSearchMatch(path = "src/D.kt")),
            truncated = false,
        )
        val globbed = call(
            """{"action":"glob","nodeId":"node-1","projectId":"p1","pattern":"src/**/*.kt","maxResults":25}""",
            "glob",
        )
        assertEquals("src/D.kt", globbed["matches"]!!.jsonArray.single().jsonObject["path"]!!.jsonPrimitive.content)
        val globRequest = gateway.projectGlobCalls.single()
        assertEquals("src/**/*.kt", globRequest.pattern)
        assertEquals(25, globRequest.maxResults)

        gateway.projectGitResult = ProjectGitResult(
            branch = "main",
            head = "abc123",
            text = "diff --stat",
            truncated = false,
        )
        val git = call(
            """{"action":"git","nodeId":"node-1","projectId":"p1","command":"diff","path":"src/A.kt","ref":"HEAD~1","limit":12}""",
            "git",
        )
        assertEquals("main", git["branch"]!!.jsonPrimitive.content)
        assertEquals("abc123", git["head"]!!.jsonPrimitive.content)
        val gitRequest = gateway.projectGitCalls.single()
        assertEquals("diff", gitRequest.command)
        assertEquals("src/A.kt", gitRequest.path)
        assertEquals("HEAD~1", gitRequest.ref)
        assertEquals(12, gitRequest.limit)
    }

    @Test
    fun unknownActionsAndExtraParametersAreRejectedWithAllowedValues() = runBlocking {
        val unknownAction = call("""{"action":"delete"}""", "bad-action")
        assertEquals("invalid_arguments", errorCode(unknownAction))
        val message = unknownAction["error"]!!.jsonObject["message"]!!.jsonPrimitive.content
        for (allowed in listOf("list", "read", "search", "grep", "glob", "git")) {
            assertTrue("error lists $allowed: $message", message.contains(allowed))
        }
        val extraForList = call("""{"action":"list","extra":true}""", "extra-list")
        assertEquals("invalid_arguments", errorCode(extraForList))
        val extraForRead = call(
            """{"action":"read","projectId":"p1","pattern":"*.kt"}""",
            "extra-read",
        )
        assertEquals("invalid_arguments", errorCode(extraForRead))
        val badGitCommand = call(
            """{"action":"git","nodeId":"node-1","projectId":"p1","command":"push"}""",
            "bad-git",
        )
        assertEquals("invalid_arguments", errorCode(badGitCommand))
        assertTrue(gateway.projectGitCalls.isEmpty())
    }
}
