package app.collab.net

import app.collab.TEST_CHANNEL_KEY
import app.collab.model.NodeAgentTool
import app.collab.model.NodeConnection
import app.collab.model.NodeEndpoint
import app.collab.model.NodeInfo
import app.collab.model.ProjectInfo
import app.collab.model.ProjectReadRequest
import app.collab.model.WorkerCreateRequest
import java.util.Collections
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okio.ByteString
import okio.ByteString.Companion.toByteString
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

class ChannelNodeClientTest {
    private val keyBytes = ByteArray(32) { 0x01 }
    private lateinit var server: FakeChannelServer

    @Before
    fun setUp() {
        server = FakeChannelServer("node-1", keyBytes)
        server.start()
    }

    @After
    fun tearDown() {
        server.shutdown()
    }

    private fun client(
        attempts: Int = 1,
        connectTimeoutFor: (NodeEndpoint) -> Long = { ChannelSocket.timeoutFor(it) },
        pingIntervalMs: Long = ChannelSocket.PING_INTERVAL_MS,
    ) = ChannelNodeClient(
        maxTransportAttempts = attempts,
        retryBaseDelayMs = 1L,
        pingIntervalMs = pingIntervalMs,
        connectTimeoutFor = connectTimeoutFor,
    )

    private fun connection(
        endpoint: NodeEndpoint = server.endpoint(),
        token: String = "device-token",
        key: String = TEST_CHANNEL_KEY,
    ) = NodeConnection(
        nodeId = "node-1",
        nodeName = "Test Node",
        deviceId = "device-1",
        token = token,
        key = key,
        endpoint = endpoint,
    )

    private fun qr(endpoint: NodeEndpoint = server.endpoint()) = QrPayload(
        nodeId = "node-1",
        name = "Test Node",
        key = TEST_CHANNEL_KEY,
        endpoints = listOf(endpoint),
        code = "one-time",
    )

    private fun summaryJson(id: String = "w1", status: String = "running"): String =
        """{"id":"$id","name":"Builder","title":"Build app","projectId":"fixture","projectName":"Fixture", """ +
            """"profileId":"small","profileName":"Small Worker","profileRevision":2,"modelAlias":"fixture", """ +
            """"modelName":"Fixture Model","effort":"high","status":"$status", """ +
            """"createdAt":"2026-01-01T00:00:00Z","updatedAt":"2026-01-01T00:00:05Z", """ +
            """"startedAt":"2026-01-01T00:00:01Z","finishedAt":"2026-01-01T00:00:04Z", """ +
            """"elapsedMs":3000,"turn":2,"currentActivity":"running tests","error":"", """ +
            """"usage":{"contextTokens":1200,"contextWindow":100000,"inputTokens":900, """ +
            """"outputTokens":120,"cachedInputTokens":300,"requests":2,"outputTokensPerSecond":15.5}, """ +
            """"counts":{"changedFiles":3,"testEvidence":1}}"""

    @Test
    fun pairPostsExactBodyWithoutBearerAndVerifiesResponseIdentity() = runTest {
        server.enqueue()
        server.requestHandler = { request, session ->
            session.respond(
                request,
                200,
                """{"nodeId":"node-1","nodeName":"Workstation","deviceId":"dev-42","deviceToken":"secret"}""",
            )
        }
        val endpoint = server.endpoint()
        val result = client().pair(qr(endpoint), endpoint, "Pixel 9")
        assertEquals("node-1", result.nodeId)
        assertEquals("Workstation", result.nodeName)
        assertEquals("dev-42", result.deviceId)
        assertEquals("secret", result.token)
        assertEquals(TEST_CHANNEL_KEY, result.key)
        assertEquals(endpoint, result.endpoint)
        assertEquals("/n/node-1", server.mock.takeRequest().path)
        val request = server.received.single()
        assertEquals("POST", request.method)
        assertEquals("/v1/pair", request.path)
        assertFalse(request.headers.containsKey("Authorization"))
        val bodyBytes = ChannelCrypto.decodeBase64Strict(request.body!!)
        val body = NodeJson.parseToJsonElement(String(bodyBytes)).jsonObject
        assertEquals(setOf("nodeId", "code", "deviceName"), body.keys)
        assertEquals("node-1", body["nodeId"]!!.jsonPrimitive.content)
        assertEquals("one-time", body["code"]!!.jsonPrimitive.content)
        assertEquals("Pixel 9", body["deviceName"]!!.jsonPrimitive.content)
    }

    @Test
    fun pairRejectsMissingOrMismatchedNodeIdAndMapsErrorBodies() = runTest {
        server.enqueue()
        server.requestHandler = { request, session ->
            session.respond(request, 200, """{"deviceId":"dev","deviceToken":"tok","nodeName":"Old"}""")
        }
        val endpoint = server.endpoint()
        val nodeClient = client()
        val missing = runCatching { nodeClient.pair(qr(endpoint), endpoint, "Pixel") }.exceptionOrNull()
        assertTrue(missing is NodeException)

        server.requestHandler = { request, session ->
            session.respond(
                request,
                200,
                """{"nodeId":"node-other","nodeName":"Other","deviceId":"dev","deviceToken":"tok"}""",
            )
        }
        val mismatch = runCatching { nodeClient.pair(qr(endpoint), endpoint, "Pixel") }.exceptionOrNull()
        assertEquals("node_identity_mismatch", (mismatch as NodeException).code)

        server.requestHandler = { request, session ->
            session.respond(request, 409, """{"error":{"code":"device_limit_reached","message":"device limit"}}""")
        }
        val error = runCatching { nodeClient.pair(qr(endpoint), endpoint, "Pixel") }.exceptionOrNull()
        assertEquals(409, (error as NodeException).status)
        assertEquals("device_limit_reached", error.code)
        assertEquals("device limit", error.message)
    }

    @Test
    fun authenticatedEndpointsSendBearerHeadersAndDecodeContracts() = runTest {
        server.enqueue()
        server.requestHandler = { request, session ->
            val response = when {
                request.path == "/v1/node" ->
                    """{"nodeId":"node-1","nodeName":"Test Node","version":"1.2.3","startedAt":"2026-01-01T00:00:00Z"}"""
                request.path == "/v1/projects" ->
                    """{"projects":[{"id":"fixture","name":"Fixture","root":"/work","activeWorkers":2}]}"""
                request.path == "/v1/agents" ->
                    """{"agents":[{"id":"small","name":"Small Worker","description":"Builds","provider":"opencode-go","modelAlias":"deepseek-v4.1-flash",""" +
                        """"modelName":"DeepSeek V4.1 Flash","modelId":"deepseek-v4.1-flash","effort":"low","revision":3,"tier":"small",""" +
                        """"executor":"builtin","role":"","configured":true},{"id":"omp-small","name":"omp Small","description":"Runs via omp",""" +
                        """"provider":"omp","modelAlias":"omp","modelName":"omp default","modelId":"","effort":"","revision":3,"tier":"small",""" +
                        """"executor":"omp","role":"smol","configured":false}]}"""
                request.path == "/v1/agents/small" ->
                    """{"id":"small","name":"Small Worker","description":"Builds","provider":"opencode-go","modelAlias":"deepseek-v4.1-flash",""" +
                        """"modelName":"DeepSeek V4.1 Flash","modelId":"deepseek-v4.1-flash","effort":"low","revision":3,"tier":"small",""" +
                        """"executor":"builtin","role":"","configured":true,"contextWindow":1000000,"contextThresholdPercent":50,""" +
                        """"prompt":"Read-only prompt","tools":[{"name":"read","description":"Read files"}]}"""
                request.path == "/v1/agents/omp-small" ->
                    """{"id":"omp-small","name":"omp Small","description":"Runs via omp","provider":"omp","modelAlias":"omp",""" +
                        """"modelName":"omp default","modelId":"","effort":"","revision":3,"tier":"small","executor":"omp",""" +
                        """"role":"smol","configured":false,"tools":[]}"""
                request.path == "/v1/providers" ->
                    """{"providers":[{"id":"kimi-code","name":"Kimi Code","configured":true}]}"""
                request.path == "/v1/project/read" ->
                    """{"path":"README.md","content":"hello"}"""
                request.path == "/v1/workers?limit=200&active=true" ->
                    """{"workers":[${summaryJson()}],"nextCursor":"cursor-1"}"""
                request.path == "/v1/workers/w1" -> summaryJson()
                request.path == "/v1/workers/w1/steer" || request.path == "/v1/workers/w1/abort" -> summaryJson(status = "cancelled")
                request.path == "/v1/workers?limit=200&after=cursor-1" ->
                    """{"workers":[${summaryJson(status = "queued")}],"nextCursor":""}"""
                request.path == "/v1/workers" -> summaryJson(status = "queued")
                else -> """{"error":{"code":"not_found","message":"unknown"}}"""
            }
            val status = if (response.contains("\"error\":{\"code\"")) 404 else 200
            session.respond(request, status, response)
        }
        val client = client()
        val connection = connection()
        val info = client.getNode(connection)
        assertEquals(NodeInfo("node-1", "Test Node", "1.2.3", "2026-01-01T00:00:00Z"), info)
        assertEquals(listOf(ProjectInfo("fixture", "Fixture", "/work", 2)), client.getProjects(connection))
        val agents = client.getAgents(connection)
        assertEquals(listOf("small", "omp-small"), agents.map { it.id })
        assertEquals("small" to "builtin", agents[0].tier to agents[0].executor)
        assertEquals(true, agents[0].configured)
        assertEquals("omp" to "smol", agents[1].executor to agents[1].role)
        assertEquals(false, agents[1].configured)
        val detail = client.getAgent(connection, "small")
        assertEquals("Read-only prompt", detail.prompt)
        assertEquals("small" to "builtin", detail.tier to detail.executor)
        assertEquals(listOf(NodeAgentTool("read", "Read files")), detail.tools)
        val ompDetail = client.getAgent(connection, "omp-small")
        assertEquals("omp" to "omp", ompDetail.provider to ompDetail.executor)
        assertEquals("smol", ompDetail.role)
        assertTrue(ompDetail.prompt.isEmpty() && ompDetail.tools.isEmpty() && ompDetail.contextWindow == 0)
        assertEquals("kimi-code", client.getProviders(connection).single().id)
        val read = client.projectRead(
            connection,
            ProjectReadRequest(projectId = "fixture", nodeId = "node-1", path = "README.md", offset = 0, limit = 10),
        )
        assertEquals("hello", read["content"]!!.jsonPrimitive.content)
        val page = client.getWorkers(connection, activeOnly = true, after = null, limit = 200)
        assertEquals("w1", page.workers.single().id)
        assertEquals("cursor-1", page.nextCursor)
        val page2 = client.getWorkers(connection, after = "cursor-1", limit = 200)
        assertEquals("queued", page2.workers.single().status)
        assertEquals("w1", client.getWorker(connection, "w1").id)
        val created = client.createWorker(
            connection,
            WorkerCreateRequest(requestId = "req-1", projectId = "fixture", profileId = "small", title = "Do it", brief = "Do it"),
        )
        assertEquals("queued", created.status)
        assertEquals("cancelled", client.steerWorker(connection, "w1", "req-2", "steer").status)
        assertEquals("cancelled", client.abortWorker(connection, "w1", "req-3").status)

        val requests = server.received
        assertEquals("/v1/node", requests[0].path)
        assertEquals("GET", requests[0].method)
        assertEquals("Bearer device-token", requests[0].headers["Authorization"])
        assertNull(requests[0].body)
        assertEquals("/v1/workers?limit=200&active=true", requests[7].path)
        assertEquals("/v1/workers?limit=200&after=cursor-1", requests[8].path)
        assertEquals("POST", requests[10].method)
        assertEquals("Bearer device-token", requests[10].headers["Authorization"])
        assertEquals("application/json; charset=utf-8", requests[10].headers["Content-Type"])
        val createBody = NodeJson.parseToJsonElement(
            String(ChannelCrypto.decodeBase64Strict(requests[10].body!!)),
        ).jsonObject
        assertEquals(setOf("requestId", "projectId", "profileId", "title", "brief"), createBody.keys)
        assertEquals("req-1", createBody["requestId"]!!.jsonPrimitive.content)
        assertEquals("Do it", createBody["title"]!!.jsonPrimitive.content)
        assertTrue(requests[11].headers.containsKey("Authorization"))
        assertTrue(requests[12].headers.containsKey("Authorization"))
        client.closeNode("node-1")
    }

    @Test
    fun requestsAreMultiplexedByIdOnOneSocketAndAnsweredOutOfOrder() = runTest {
        server.enqueue()
        val requests = Collections.synchronizedList(mutableListOf<ChannelRequest>())
        val bothReceived = CompletableDeferred<Unit>()
        server.requestHandler = { request, _ ->
            requests += request
            if (requests.size == 2) bothReceived.complete(Unit)
        }
        val client = client()
        val connection = connection()
        val first = async { client.getWorker(connection, "w1") }
        val second = async { client.getWorker(connection, "w2") }
        bothReceived.await()
        val ordered = requests.toList()
        assertEquals(listOf("r1", "r2"), ordered.map { it.id })
        val session = server.currentSession!!
        session.respond(ordered[1], 200, summaryJson(id = "w2", status = "idle"))
        session.respond(ordered[0], 200, summaryJson(id = "w1", status = "running"))
        assertEquals("w1", first.await().id)
        assertEquals("w2", second.await().id)
        assertEquals(1, server.mock.requestCount)
        client.closeNode("node-1")
    }

    @Test
    fun reopensSocketOnFailureAndRetriesIdempotentTransport() = runTest {
        server.enqueueCloseOnOpen(ChannelCloseCodes.NODE_OFFLINE)
        server.enqueue()
        server.requestHandler = { request, session ->
            session.respond(
                request,
                200,
                """{"nodeId":"node-1","nodeName":"Test Node","version":"1","startedAt":"x"}""",
            )
        }
        val client = client(attempts = 2)
        val info = client.getNode(connection())
        assertEquals("node-1", info.nodeId)
        assertEquals(2, server.mock.requestCount)
        client.closeNode("node-1")
    }

    @Test
    fun nonIdempotentPairIsNotRetriedAndOfflineCloseMapsToTransportError() = runTest {
        server.enqueueCloseOnOpen(ChannelCloseCodes.NODE_OFFLINE)
        val endpoint = server.endpoint()
        val error = runCatching { client(attempts = 3).pair(qr(endpoint), endpoint, "Pixel") }.exceptionOrNull()
        assertTrue(error is NodeTransportException)
        assertEquals("Agent Node is offline", error!!.message)
        assertEquals(1, server.mock.requestCount)
    }

    @Test
    fun authFailureCloseMapsToNodeException401WithoutRetry() = runTest {
        server.enqueue(rejectAuth = true)
        val error = runCatching { client(attempts = 3).getNode(connection()) }.exceptionOrNull()
        assertTrue(error is NodeException)
        assertEquals(401, (error as NodeException).status)
        assertEquals("channel_auth", error.code)
        assertEquals(1, server.mock.requestCount)
    }

    @Test
    fun handshakeTimeoutMapsToTransportError() = runTest {
        server.enqueueNoChallenge()
        val error = runCatching {
            client(connectTimeoutFor = { 50L }).getNode(connection())
        }.exceptionOrNull()
        assertTrue(error is NodeTransportException)
        assertTrue(error!!.message!!.contains("timed out"))
    }

    @Test
    fun clientSendsKeepalivePings() = runBlocking {
        server.enqueue()
        server.requestHandler = { request, session ->
            session.respond(
                request,
                200,
                """{"nodeId":"node-1","nodeName":"Test Node","version":"1","startedAt":"x"}""",
            )
        }
        val client = client(pingIntervalMs = 25L)
        client.getNode(connection())
        withTimeout(3_000L) {
            while (server.pings.get() == 0) delay(10)
        }
        assertTrue(server.pings.get() >= 1)
        client.closeNode("node-1")
    }

    @Test
    fun receivedFramesAreDecryptedWithKnownConnectionKey() = runTest {
        server.enqueue()
        val expected = AtomicInteger(0)
        server.requestHandler = { request, session ->
            expected.incrementAndGet()
            session.respond(request, 200, summaryJson(id = "w1", status = "idle"))
        }
        val client = client()
        assertEquals("idle", client.getWorker(connection(), "w1").status)
        assertEquals(1, expected.get())
        assertNotNull(server.currentSession?.lastHello)
        client.closeNode("node-1")
    }

    private class FakeChannelServer(
        private val nodeId: String,
        private val keyBytes: ByteArray,
    ) {
        val mock = MockWebServer()
        val received: MutableList<ChannelRequest> = Collections.synchronizedList(mutableListOf())
        val pings = AtomicInteger(0)
        @Volatile var requestHandler: (ChannelRequest, Session) -> Unit = { request, session ->
            session.respond(request, 200, "{}")
        }
        @Volatile var rejectAuth: Boolean = false
        @Volatile var currentSession: Session? = null

        fun start() {
            mock.start()
        }

        fun shutdown() {
            runCatching { mock.shutdown() }
        }

        fun endpoint(type: String = "lan"): NodeEndpoint =
            NodeEndpoint(type, "ws://${mock.hostName}:${mock.port}")

        fun enqueue(rejectAuth: Boolean = false) {
            val session = Session(nodeId, keyBytes, rejectAuth || this.rejectAuth)
            session.onRequest = { request ->
                received += request
                requestHandler(request, session)
            }
            mock.enqueue(MockResponse().withWebSocketUpgrade(session))
        }

        fun enqueueCloseOnOpen(code: Int) {
            mock.enqueue(
                MockResponse().withWebSocketUpgrade(object : WebSocketListener() {
                    override fun onOpen(webSocket: WebSocket, response: Response) {
                        webSocket.close(code, "closed")
                    }
                }),
            )
        }

        fun enqueueNoChallenge() {
            mock.enqueue(MockResponse().withWebSocketUpgrade(object : WebSocketListener() {}))
        }

        inner class Session(
            private val nodeId: String,
            private val keyBytes: ByteArray,
            private val rejectAuth: Boolean,
        ) : WebSocketListener() {
            @Volatile var onRequest: (ChannelRequest) -> Unit = {}
            @Volatile var lastHello: ChannelControlFrame.Hello? = null
            private val serverNonce = ByteArray(16) { 0x02 }
            private val saltN = ByteArray(32) { 0x05 }
            private val accessKey = ChannelCrypto.accessKey(keyBytes)
            private var webSocket: WebSocket? = null
            private var sender: SealedFrameSender? = null
            private var receiver: SealedFrameReceiver? = null

            override fun onOpen(webSocket: WebSocket, response: Response) {
                this.webSocket = webSocket
                currentSession = this
                webSocket.send(ChannelControlCodec.encode(ChannelControlFrame.Challenge(1, serverNonce)))
            }

            override fun onMessage(webSocket: WebSocket, text: String) {
                val frame = runCatching { ChannelControlCodec.parse(text) }.getOrNull()
                if (frame == null) {
                    webSocket.close(ChannelCloseCodes.BAD_FRAME, "bad control")
                    return
                }
                when (frame) {
                    is ChannelControlFrame.Hello -> {
                        lastHello = frame
                        val expected = ChannelCrypto.helloMac(accessKey, serverNonce, frame.clientNonce)
                        if (rejectAuth || frame.v != 1 || frame.nodeId != nodeId || !expected.contentEquals(frame.mac)) {
                            webSocket.close(ChannelCloseCodes.AUTH_FAILED, "auth failed")
                            return
                        }
                        val connKey = ChannelCrypto.connectionKey(keyBytes, frame.saltA, saltN)
                        sender = SealedFrameSender(connKey, ChannelCrypto.DIR_NODE_TO_APP.toByte())
                        receiver = SealedFrameReceiver(connKey, ChannelCrypto.DIR_APP_TO_NODE.toByte())
                        webSocket.send(
                            ChannelControlCodec.encode(
                                ChannelControlFrame.Welcome(1, saltN, "Test Node", "1.2.3"),
                            ),
                        )
                    }

                    is ChannelControlFrame.Ping -> {
                        pings.incrementAndGet()
                        webSocket.send(ChannelControlCodec.encode(ChannelControlFrame.Pong))
                    }

                    else -> webSocket.close(ChannelCloseCodes.BAD_FRAME, "unexpected control")
                }
            }

            override fun onMessage(webSocket: WebSocket, bytes: ByteString) {
                val currentReceiver = receiver
                if (currentReceiver == null) {
                    webSocket.close(ChannelCloseCodes.BAD_FRAME, "not ready")
                    return
                }
                val plaintext = try {
                    currentReceiver.open(bytes.toByteArray())
                } catch (e: ChannelFrameException) {
                    webSocket.close(e.closeCode, "frame")
                    return
                }
                val request = runCatching {
                    ChannelPayloadJson.decodeFromString(ChannelRequest.serializer(), String(plaintext, Charsets.UTF_8))
                }.getOrNull() ?: run {
                    webSocket.close(ChannelCloseCodes.BAD_FRAME, "bad request")
                    return
                }
                onRequest(request)
            }

            fun respond(
                request: ChannelRequest,
                status: Int,
                body: String = "",
                headers: Map<String, String> = emptyMap(),
            ) {
                val bodyBytes = body.toByteArray(Charsets.UTF_8)
                val response = ChannelResponse(
                    id = request.id,
                    status = status,
                    headers = headers,
                    body = bodyBytes.takeIf { it.isNotEmpty() }?.let { ChannelCrypto.encodeBase64(it) },
                )
                val plaintext = ChannelPayloadJson.encodeToString(ChannelResponse.serializer(), response)
                    .toByteArray(Charsets.UTF_8)
                val frame = sender!!.seal(plaintext)
                check(webSocket!!.send(frame.toByteString()))
            }
        }
    }
}
