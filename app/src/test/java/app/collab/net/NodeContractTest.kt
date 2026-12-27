package app.collab.net

import app.collab.model.NodeAgent
import app.collab.model.NodeAgentDetail
import app.collab.model.NodeAgentTool
import app.collab.model.NodeInfo
import app.collab.model.NodeProvider
import app.collab.model.PairRequest
import app.collab.model.PairResponse
import app.collab.model.ProjectInfo
import app.collab.model.WorkerAbortRequest
import app.collab.model.WorkerCreateRequest
import app.collab.model.WorkerSteerRequest
import app.collab.model.WorkerSummary
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

class NodeContractTest {
    private lateinit var server: MockWebServer

    @Before
    fun setUp() {
        server = MockWebServer()
        server.start()
    }

    @After
    fun tearDown() {
        runCatching { server.shutdown() }
    }

    private fun originFor(host: String = "localhost"): String = "http://$host:${server.port}"

    private fun client(attempts: Int = 1): HttpNodeClient = HttpNodeClient(
        maxTransportAttempts = attempts,
        retryBaseDelayMs = 1L,
    )

    private fun connection(token: String = "device-token", origin: String = originFor()) =
        NodeConnection(
            nodeId = "node-1",
            origin = origin,
            nodeName = "Test Node",
            deviceId = "device-1",
            token = token,
        )

    private fun qrJson(
        nodeId: String = "node-1",
        origin: String = originFor(),
        code: String = "one-time",
        name: String = "Test Node",
    ): String = """{"v":1,"nodeId":"$nodeId","origin":"$origin","code":"$code","name":"$name"}"""

    private fun summaryJson(
        id: String = "w1",
        status: String = "running",
        extra: String = "",
    ): String = """{"id":"$id","name":"Builder","projectId":"fixture","projectName":"Fixture", """ +
        """"profileId":"task","profileName":"Task","profileRevision":2,"modelAlias":"fixture", """ +
        """"modelName":"Fixture Model","effort":"high","status":"$status", """ +
        """"createdAt":"2026-01-01T00:00:00Z","updatedAt":"2026-01-01T00:00:05Z", """ +
        """"startedAt":"2026-01-01T00:00:01Z","finishedAt":"2026-01-01T00:00:04Z", """ +
        """"elapsedMs":3000,"turn":2,"currentActivity":"running tests","error":"", """ +
        """"usage":{"contextTokens":1200,"contextWindow":100000,"inputTokens":900, """ +
        """"outputTokens":120,"cachedInputTokens":300,"requests":2,"outputTokensPerSecond":15.5}, """ +
        """"counts":{"changedFiles":3,"testEvidence":1}$extra}"""

    @Test
    fun qrValidationRequiresExactLatestKeysNodeIdHttpOriginCodeAndName() {
        val parsed = QrPayloadParser.parse(qrJson())
        assertEquals("node-1", parsed.nodeId)
        assertEquals(originFor(), parsed.origin)
        assertEquals("one-time", parsed.code)
        assertEquals("Test Node", parsed.name)
        assertEquals("http://example.com", QrPayloadParser.normalizeOrigin("http://example.com/"))
        assertEquals("http://192.168.1.20:7443", QrPayloadParser.normalizeOrigin("http://192.168.1.20:7443"))

        val invalid = listOf(
            // Older QR without nodeId and newer payloads with extra fields are rejected.
            """{"v":1,"origin":"http://example.com:7443","code":"c","name":"n"}""",
            """{"v":1,"nodeId":"node-1","origin":"http://example.com:7443","code":"c","name":"n","token":"t"}""",
            qrJson(nodeId = ""),
            qrJson(nodeId = "-bad"),
            qrJson(nodeId = "bad node"),
            qrJson(nodeId = "a".repeat(65)),
            qrJson(origin = "https://example.com"),
            qrJson(origin = "http://localhost:7443/api"),
            qrJson(origin = "http://localhost:7443?x=1"),
            qrJson(origin = "http://localhost:7443#frag"),
            qrJson(origin = "http://user:pass@localhost:7443"),
            qrJson(origin = "http://"),
            qrJson(code = ""),
            qrJson(code = "bad code"),
            qrJson(code = "bad\\ncode"),
            qrJson(code = "c".repeat(257)),
            qrJson(name = ""),
            qrJson(name = "n".repeat(101)),
            """{"v":2,"nodeId":"node-1","origin":"http://example.com","code":"c","name":"n"}""",
            """{"v":"1","nodeId":"node-1","origin":"http://example.com","code":"c","name":"n"}""",
            """{"v":1,"nodeId":123,"origin":"http://example.com","code":"c","name":"n"}""",
            "not json",
        )
        for (raw in invalid) {
            assertThrows("Expected invalid QR: $raw", QrFormatException::class.java) {
                QrPayloadParser.parse(raw)
            }
        }
    }

    @Test
    fun pairPostsExactBodyWithoutBearerAndVerifiesResponseIdentity() = runTest {
        server.enqueue(
            MockResponse().setBody(
                """{"nodeId":"node-1","nodeName":"Workstation","deviceId":"dev-42","deviceToken":"secret"}""",
            ),
        )
        val qr = QrPayloadParser.parse(qrJson())
        val paired = client().pair(qr, "Pixel 9")
        assertEquals("node-1", paired.nodeId)
        assertEquals(originFor(), paired.origin)
        assertEquals("Workstation", paired.nodeName)
        assertEquals("dev-42", paired.deviceId)
        assertEquals("secret", paired.token)
        val request = server.takeRequest()
        assertEquals("POST", request.method)
        assertEquals("/v1/pair", request.path)
        assertEquals(null, request.getHeader("Authorization"))
        val body = NodeJson.parseToJsonElement(request.body.readUtf8()).jsonObject
        assertEquals(setOf("nodeId", "code", "deviceName"), body.keys)
        assertEquals("node-1", body["nodeId"]!!.jsonPrimitive.content)
        assertEquals("one-time", body["code"]!!.jsonPrimitive.content)
        assertEquals("Pixel 9", body["deviceName"]!!.jsonPrimitive.content)
    }

    @Test
    fun pairRejectsOldResponseMissingNodeIdOrMismatchedNodeId() = runTest {
        server.enqueue(MockResponse().setBody("""{"deviceId":"dev","deviceToken":"tok","nodeName":"Old"}"""))
        val qr = QrPayloadParser.parse(qrJson())
        val old = runCatching { client().pair(qr, "Pixel") }.exceptionOrNull()
        assertTrue(old is NodeException)

        server.enqueue(
            MockResponse().setBody(
                """{"nodeId":"node-other","nodeName":"Other","deviceId":"dev","deviceToken":"tok"}""",
            ),
        )
        val mismatch = runCatching { client().pair(qr, "Pixel") }.exceptionOrNull()
        assertTrue(mismatch is NodeException)
        assertEquals("node_identity_mismatch", (mismatch as NodeException).code)
    }

    @Test
    fun pairErrorBodyMapsStatusAndCode() = runTest {
        server.enqueue(
            MockResponse().setResponseCode(409)
                .setBody("""{"error":{"code":"device_limit_reached","message":"device limit"}}"""),
        )
        val error = runCatching { client().pair(QrPayloadParser.parse(qrJson()), "Pixel") }
            .exceptionOrNull() as NodeException
        assertEquals(409, error.status)
        assertEquals("device_limit_reached", error.code)
        assertEquals("device limit", error.message)
    }

    @Test
    fun authenticatedMetadataEndpointsMatchFinalContract() = runTest {
        server.enqueue(
            MockResponse().setBody(
                """{"nodeId":"node-1","nodeName":"Test Node","version":"1.2.3","startedAt":"2026-01-01T00:00:00Z"}""",
            ),
        )
        val info = client().getNode(connection())
        assertEquals(NodeInfo("node-1", "Test Node", "1.2.3", "2026-01-01T00:00:00Z"), info)
        val nodeRequest = server.takeRequest()
        assertEquals("/v1/node", nodeRequest.path)
        assertEquals("Bearer device-token", nodeRequest.getHeader("Authorization"))

        server.enqueue(
            MockResponse().setBody("""{"projects":[{"id":"fixture","name":"Fixture","root":"/work","activeWorkers":2}]}"""),
        )
        val projects = client().getProjects(connection())
        assertEquals(listOf(ProjectInfo("fixture", "Fixture", "/work", 2)), projects)
        assertEquals("/v1/projects", server.takeRequest().path)

        server.enqueue(
            MockResponse().setBody(
                """{"agents":[{"id":"task","name":"Task","description":"Builds", """ +
                    """"provider":"kimi","modelAlias":"k3","modelName":"Kimi","modelId":"k3.1-pro", """ +
                    """"effort":"high","revision":3}]}""",
            ),
        )
        val agents = client().getAgents(connection())
        assertEquals(listOf(NodeAgent("task", "Task", "Builds", "kimi", "k3", "Kimi", "k3.1-pro", "high", 3)), agents)
        assertEquals("/v1/agents", server.takeRequest().path)

        server.enqueue(
            MockResponse().setBody(
                """{"id":"task","name":"Task","description":"Builds", """ +
                    """"provider":"kimi","modelAlias":"k3","modelName":"Kimi","modelId":"k3.1-pro", """ +
                    """"effort":"high","revision":3,"contextWindow":1000000,"contextThresholdPercent":50, """ +
                    """"prompt":"Read-only prompt","tools":[{"name":"read","description":"Read files"}]}""",
            ),
        )
        val detail = client().getAgent(connection(), "task")
        assertEquals(
            NodeAgentDetail(
                id = "task",
                name = "Task",
                description = "Builds",
                provider = "kimi",
                modelAlias = "k3",
                modelName = "Kimi",
                modelId = "k3.1-pro",
                effort = "high",
                revision = 3,
                contextWindow = 1_000_000,
                contextThresholdPercent = 50,
                prompt = "Read-only prompt",
                tools = listOf(NodeAgentTool("read", "Read files")),
            ),
            detail,
        )
        val detailRequest = server.takeRequest()
        assertEquals("/v1/agents/task", detailRequest.path)
        assertEquals("Bearer device-token", detailRequest.getHeader("Authorization"))

        server.enqueue(
            MockResponse().setBody(
                """{"providers":[{"id":"kimi-code","name":"Kimi Code","configured":true}, """ +
                    """{"id":"opencode-go","name":"OpenCode Go","configured":false}]}""",
            ),
        )
        val providers = client().getProviders(connection())
        assertEquals(
            listOf(
                NodeProvider("kimi-code", "Kimi Code", true),
                NodeProvider("opencode-go", "OpenCode Go", false),
            ),
            providers,
        )
        val providersRequest = server.takeRequest()
        assertEquals("/v1/providers", providersRequest.path)
        assertEquals("Bearer device-token", providersRequest.getHeader("Authorization"))
    }

    @Test
    fun agentDetailPropagatesUnknownAgentError() = runTest {
        server.enqueue(
            MockResponse()
                .setResponseCode(404)
                .setBody("""{"error":{"code":"not_found","message":"Unknown child agent"}}"""),
        )
        val error = try {
            client().getAgent(connection(), "missing")
            null
        } catch (e: NodeException) {
            e
        }
        assertEquals(404, error?.status)
        assertEquals("not_found", error?.code)
        assertEquals("/v1/agents/missing", server.takeRequest().path)
    }

    @Test
    fun projectsReadUsesExactPostBody() = runTest {
        server.enqueue(MockResponse().setBody("""{"path":"README.md","content":"hello"}"""))
        val result = client().readProject(connection(), "fixture", "README.md", 10, 200)
        assertEquals("hello", result["content"]!!.jsonPrimitive.content)
        val request = server.takeRequest()
        assertEquals("POST", request.method)
        assertEquals("/v1/projects/read", request.path)
        val body = NodeJson.parseToJsonElement(request.body.readUtf8()).jsonObject
        assertEquals(setOf("projectId", "path", "offset", "limit"), body.keys)
        assertEquals("fixture", body["projectId"]!!.jsonPrimitive.content)
        assertEquals("README.md", body["path"]!!.jsonPrimitive.content)
        assertEquals(10, body["offset"]!!.jsonPrimitive.intOrNull)
        assertEquals(200, body["limit"]!!.jsonPrimitive.intOrNull)
    }

    @Test
    fun workersListSupportsLimitActiveAndCursorAndParsesSummaryOnly() = runTest {
        val legacyFields = summaryJson(id = "w2", status = "queued")
            .dropLast(1) + ""","result":"legacy secret output","brief":"legacy brief"}"""
        server.enqueue(
            MockResponse().setBody(
                """{"workers":[${summaryJson()},$legacyFields],"nextCursor":"w2"}""",
            ),
        )
        val page = client().getWorkers(connection(), activeOnly = true, after = "w1", limit = 200)
        assertEquals("w2", page.nextCursor)
        assertEquals(2, page.workers.size)
        val w1 = page.workers[0]
        assertEquals(WorkerSummary.serializer(), WorkerSummary.serializer())
        assertEquals("w1", w1.id)
        assertEquals("Builder", w1.name)
        assertEquals("fixture", w1.projectId)
        assertEquals("Fixture", w1.projectName)
        assertEquals("task", w1.profileId)
        assertEquals("Task", w1.profileName)
        assertEquals(2, w1.profileRevision)
        assertEquals("fixture", w1.modelAlias)
        assertEquals("Fixture Model", w1.modelName)
        assertEquals("high", w1.effort)
        assertEquals("running", w1.status)
        assertEquals(3000L, w1.elapsedMs)
        assertEquals(2, w1.turn)
        assertEquals("running tests", w1.currentActivity)
        assertEquals(1200, w1.usage.contextTokens)
        assertEquals(100000, w1.usage.contextWindow)
        assertEquals(900, w1.usage.inputTokens)
        assertEquals(120, w1.usage.outputTokens)
        assertEquals(300, w1.usage.cachedInputTokens)
        assertEquals(2, w1.usage.requests)
        assertEquals(15.5, w1.usage.outputTokensPerSecond!!, 0.0001)
        assertEquals(3, w1.counts.changedFiles)
        assertEquals(1, w1.counts.testEvidence)
        assertEquals("queued", page.workers[1].status)
        val request = server.takeRequest()
        assertEquals("/v1/workers?limit=200&active=true&after=w1", request.path)
        assertEquals("Bearer device-token", request.getHeader("Authorization"))
    }

    @Test
    fun workerSummaryAllowsOmittedOptionalTimesActivityAndNullUsageFields() = runTest {
        val json = """{"id":"w1","name":"Builder","projectId":"p","projectName":"P","profileId":"task", """ +
            """"profileName":"Task","profileRevision":1,"modelAlias":"m","modelName":"Model","effort":"high", """ +
            """"status":"idle","createdAt":"2026-01-01T00:00:00Z","updatedAt":"2026-01-01T00:00:01Z", """ +
            """"elapsedMs":0,"turn":0,"error":"","usage":{"contextTokens":null,"contextWindow":null, """ +
            """"inputTokens":null,"outputTokens":null,"cachedInputTokens":null,"requests":null,"outputTokensPerSecond":null}, """ +
            """"counts":{"changedFiles":2,"testEvidence":0}}"""
        server.enqueue(MockResponse().setBody(json))
        val worker = client().getWorker(connection(), "w1")
        assertEquals("idle", worker.status)
        assertEquals(0L, worker.startedAt)
        assertEquals(0L, worker.finishedAt)
        assertEquals("", worker.currentActivity)
        assertEquals(null, worker.usage.contextTokens)
        assertEquals(null, worker.usage.outputTokensPerSecond)
        assertEquals(2, worker.counts.changedFiles)
        assertEquals("/v1/workers/w1", server.takeRequest().path)
    }

    @Test
    fun createWorkerSendsExactSummaryRequestWithoutOverridesAndSurfacesErrors() = runTest {
        server.enqueue(MockResponse().setResponseCode(201).setBody(summaryJson(id = "w-new", status = "queued")))
        val created = client().createWorker(
            connection(),
            WorkerCreateRequest("req-1", "fixture", "task", "Implement the task"),
        )
        assertEquals("w-new", created.id)
        val request = server.takeRequest()
        assertEquals("POST", request.method)
        assertEquals("/v1/workers", request.path)
        val body = NodeJson.parseToJsonElement(request.body.readUtf8()).jsonObject
        assertEquals(setOf("requestId", "projectId", "profileId", "brief"), body.keys)
        assertEquals("req-1", body["requestId"]!!.jsonPrimitive.content)
        assertEquals("fixture", body["projectId"]!!.jsonPrimitive.content)
        assertEquals("task", body["profileId"]!!.jsonPrimitive.content)
        assertEquals("Implement the task", body["brief"]!!.jsonPrimitive.content)
        assertFalse(body.containsKey("modelAlias"))
        assertFalse(body.containsKey("effort"))

        server.enqueue(
            MockResponse().setResponseCode(409)
                .setBody("""{"error":{"code":"provider_not_configured","message":"provider missing"}}"""),
        )
        val error = runCatching {
            client().createWorker(connection(), WorkerCreateRequest("req-2", "fixture", "task", "x"))
        }.exceptionOrNull() as NodeException
        assertEquals(409, error.status)
        assertEquals("provider_not_configured", error.code)
    }

    @Test
    fun steerAndAbortUseExactRequestBodiesAndReturnSummary() = runTest {
        server.enqueue(MockResponse().setBody(summaryJson(id = "w1", status = "running")))
        val steered = client().steerWorker(connection(), "w1", "steer-req", "Please add tests")
        assertEquals("w1", steered.id)
        val steerRequest = server.takeRequest()
        assertEquals("/v1/workers/w1/steer", steerRequest.path)
        val steerBody = NodeJson.parseToJsonElement(steerRequest.body.readUtf8()).jsonObject
        assertEquals(setOf("requestId", "message"), steerBody.keys)
        assertEquals("steer-req", steerBody["requestId"]!!.jsonPrimitive.content)
        assertEquals("Please add tests", steerBody["message"]!!.jsonPrimitive.content)

        server.enqueue(MockResponse().setBody(summaryJson(id = "w1", status = "cancelled")))
        val aborted = client().abortWorker(connection(), "w1", "abort-req")
        assertEquals("cancelled", aborted.status)
        val abortRequest = server.takeRequest()
        assertEquals("/v1/workers/w1/abort", abortRequest.path)
        val abortBody = NodeJson.parseToJsonElement(abortRequest.body.readUtf8()).jsonObject
        assertEquals(setOf("requestId"), abortBody.keys)
        assertEquals("abort-req", abortBody["requestId"]!!.jsonPrimitive.content)
    }

    @Test
    fun modelJsonUsesExactLatestRequestAndResponseKeys() {
        val pair = NodeJson.parseToJsonElement(
            NodeJson.encodeToString(PairRequest.serializer(), PairRequest("n", "c", "d")),
        ).jsonObject
        assertEquals(setOf("nodeId", "code", "deviceName"), pair.keys)
        val pairResponse = NodeJson.decodeFromString(
            PairResponse.serializer(),
            """{"nodeId":"n","nodeName":"N","deviceId":"d","deviceToken":"t"}""",
        )
        assertEquals("n", pairResponse.nodeId)
        val create = NodeJson.parseToJsonElement(
            NodeJson.encodeToString(
                WorkerCreateRequest.serializer(),
                WorkerCreateRequest("r", "p", "pr", "b"),
            ),
        ).jsonObject
        assertEquals(setOf("requestId", "projectId", "profileId", "brief"), create.keys)
        val steer = NodeJson.parseToJsonElement(
            NodeJson.encodeToString(WorkerSteerRequest.serializer(), WorkerSteerRequest("r", "m")),
        ).jsonObject
        assertEquals(setOf("requestId", "message"), steer.keys)
        val abort = NodeJson.parseToJsonElement(
            NodeJson.encodeToString(WorkerAbortRequest.serializer(), WorkerAbortRequest("r")),
        ).jsonObject
        assertEquals(setOf("requestId"), abort.keys)
    }

    @Test
    fun transportFailureRetriesOnlyForSafeRetryAndThenReportsTransportException() = runTest {
        server.enqueue(MockResponse().setSocketPolicy(okhttp3.mockwebserver.SocketPolicy.DISCONNECT_AT_START))
        server.enqueue(
            MockResponse().setBody(
                """{"nodeId":"node-1","nodeName":"N","version":"1","startedAt":"2026-01-01T00:00:00Z"}""",
            ),
        )
        val info = client(attempts = 2).getNode(connection())
        assertEquals("node-1", info.nodeId)
        assertEquals(2, server.requestCount)

        server.enqueue(MockResponse().setSocketPolicy(okhttp3.mockwebserver.SocketPolicy.DISCONNECT_AT_START))
        val failure = runCatching { client(attempts = 1).getNode(connection()) }.exceptionOrNull()
        assertTrue(failure is NodeTransportException)
    }

    @Test
    fun nodeResponseWithMissingNodeIdIsDecodedAsDefaultAndMustBeCheckedByCaller() = runTest {
        server.enqueue(MockResponse().setBody("""{"nodeName":"Only Name"}"""))
        val info = client().getNode(connection())
        assertEquals("", info.nodeId)
        assertEquals("Only Name", info.nodeName)
    }
}
