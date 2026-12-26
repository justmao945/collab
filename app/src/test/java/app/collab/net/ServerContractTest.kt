package app.collab.net

import app.collab.model.ProfileWriteRequest
import app.collab.model.WorkerCreateRequest
import java.time.Instant
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.SocketPolicy
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

class ServerContractTest {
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

    private fun client(attempts: Int = 3): HttpServerClient {
        return HttpServerClient(
            maxTransportAttempts = attempts,
            retryBaseDelayMs = 5L,
        )
    }

    private fun connection(
        token: String = "device-token",
        origin: String = originFor(),
    ): ServerConnection =
        ServerConnection(
            origin = origin,
            serverName = "Test Server",
            deviceId = "device-1",
            token = token,
        )

    private fun qrJson(
        origin: String = originFor(),
        code: String = "one-time",
        name: String = "Test Server",
    ): String = """{"v":1,"origin":"$origin","code":"$code","name":"$name"}"""

    @Test
    fun qrPayloadValidationRequiresV1HttpOriginHostAndPairCode() {
        val parsed = QrPayloadParser.parse(qrJson())
        assertEquals(originFor(), parsed.origin)
        assertTrue(parsed.origin.startsWith("http://"))
        assertEquals("one-time", parsed.code)
        assertEquals("Test Server", parsed.name)

        assertEquals("http://example.com", QrPayloadParser.normalizeOrigin("http://example.com/"))
        assertEquals("http://example.com:7443", QrPayloadParser.normalizeOrigin("http://example.com:7443"))
        assertEquals(
            "http://192.168.1.20:7443",
            QrPayloadParser.normalizeOrigin("http://192.168.1.20:7443"),
        )

        val invalid = listOf(
            qrJson(origin = "https://localhost:${server.port}"),
            qrJson(origin = "https://example.com"),
            qrJson(origin = "http://localhost:${server.port}/api"),
            qrJson(origin = "http://localhost:${server.port}?x=1"),
            qrJson(origin = "http://localhost:${server.port}#frag"),
            qrJson(origin = "http://user:pass@localhost:${server.port}"),
            qrJson(origin = "ftp://localhost:${server.port}"),
            qrJson(origin = "http://"),
            qrJson(origin = "http://:7443"),
            qrJson(code = ""),
            qrJson(code = "bad code"),
            qrJson(code = "bad\\ncode"),
            """{"v":2,"origin":"http://example.com","code":"c"}""",
            """{"v":1,"origin":"https://example.com","code":"c","spki":"AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA="}""",
            "not json",
            """{"v":1,"origin":"http://example.com"}""",
            """{"code":"c"}""",
        )
        for (raw in invalid) {
            assertThrows("Expected invalid QR: $raw", QrFormatException::class.java) {
                QrPayloadParser.parse(raw)
            }
        }
    }

    @Test
    fun pairUsesQrHttpOriginWithoutBearerTokenThenAuthenticatedRequestsSendBearer() = runTest {
        server.enqueue(
            MockResponse().setBody(
                """{"deviceId":"dev-42","deviceToken":"secret-token","serverName":"Workstation"}""",
            ),
        )
        val qr = QrPayloadParser.parse(qrJson())
        val paired = client().pair(qr, "Pixel 9")
        assertEquals(originFor(), paired.origin)
        assertTrue(paired.origin.startsWith("http://"))
        assertEquals("dev-42", paired.deviceId)
        assertEquals("secret-token", paired.token)
        assertEquals("Workstation", paired.serverName)

        val pairRequest = server.takeRequest()
        assertEquals("POST", pairRequest.method)
        assertEquals("/v1/pair", pairRequest.path)
        assertEquals(null, pairRequest.getHeader("Authorization"))
        val pairBody = ServerJson.parseToJsonElement(pairRequest.body.readUtf8()).jsonObject
        assertEquals("one-time", pairBody["code"]!!.jsonPrimitive.content)
        assertEquals("Pixel 9", pairBody["deviceName"]!!.jsonPrimitive.content)

        server.enqueue(
            MockResponse().setBody(
                """{"projects":[{"id":"p1","name":"App","maxWorkers":2,"defaultProfileId":"prof-1"}]}""",
            ),
        )
        val projects = client().getProjects(connection())
        assertEquals("p1", projects.single().id)
        assertFalse("obsolete project allowWrite may be absent", projects.single().allowWrite)
        val projectsRequest = server.takeRequest()
        assertEquals("GET", projectsRequest.method)
        assertEquals("/v1/projects", projectsRequest.path)
        assertEquals("Bearer device-token", projectsRequest.getHeader("Authorization"))

        server.enqueue(
            MockResponse().setBody(
                """{"models":[{"alias":"kimi","name":"Kimi K2","provider":"kimi","modelId":"k2","efforts":["low","high"],"defaultEffort":"low"}]}""",
            ),
        )
        val models = client().getCatalog(connection())
        assertEquals("kimi", models.single().alias)
        assertEquals(listOf("low", "high"), models.single().efforts)
        val catalogRequest = server.takeRequest()
        assertEquals("/v1/catalog", catalogRequest.path)
        assertEquals("Bearer device-token", catalogRequest.getHeader("Authorization"))
    }

    @Test
    fun profileCrudBodiesRevisionsArchivalAndErrorsMatchContract() = runTest {
        server.enqueue(MockResponse().setBody(profileJson(id = "prof-1", revision = 1)))
        val created = client().createProfile(
            connection(),
            ProfileWriteRequest(
                id = null,
                name = "Builder",
                intendedUse = "Write code",
                prompt = "Do it",
                modelAlias = "kimi",
                effort = "high",
                revision = null,
            ),
        )
        assertEquals("prof-1", created.id)
        val createRequest = server.takeRequest()
        assertEquals("POST", createRequest.method)
        assertEquals("/v1/profiles", createRequest.path)
        val createBody = ServerJson.parseToJsonElement(createRequest.body.readUtf8()).jsonObject
        assertEquals("Builder", createBody["name"]!!.jsonPrimitive.content)
        assertEquals("Write code", createBody["intendedUse"]!!.jsonPrimitive.content)
        assertEquals("Do it", createBody["prompt"]!!.jsonPrimitive.content)
        assertEquals("kimi", createBody["modelAlias"]!!.jsonPrimitive.content)
        assertEquals("high", createBody["effort"]!!.jsonPrimitive.content)
        assertFalse(createBody.containsKey("toolPolicy"))
        assertFalse(createBody.containsKey("defaultProjectId"))
        assertFalse(createBody.containsKey("revision"))

        server.enqueue(MockResponse().setBody(profileJson(id = "prof-1", revision = 2)))
        val updated = client().updateProfile(
            connection(),
            "prof-1",
            ProfileWriteRequest(
                id = "prof-1",
                slug = "builder",
                name = "Builder 2",
                intendedUse = "Write code",
                prompt = "Do it",
                modelAlias = "kimi",
                effort = "",
                revision = 1,
            ),
        )
        assertEquals(2, updated.revision)
        val updateRequest = server.takeRequest()
        assertEquals("PUT", updateRequest.method)
        assertEquals("/v1/profiles/prof-1", updateRequest.path)
        val updateBody = ServerJson.parseToJsonElement(updateRequest.body.readUtf8()).jsonObject
        assertEquals(1, updateBody["revision"]!!.jsonPrimitive.intOrNull)
        assertEquals("prof-1", updateBody["id"]!!.jsonPrimitive.content)
        assertEquals("builder", updateBody["slug"]!!.jsonPrimitive.content)
        assertEquals("", updateBody["effort"]!!.jsonPrimitive.content)
        assertFalse(updateBody.containsKey("toolPolicy"))
        assertFalse(updateBody.containsKey("defaultProjectId"))

        server.enqueue(
            MockResponse().setResponseCode(409).setBody(
                """{"error":{"code":"revision_conflict","message":"Profile revision changed"}}""",
            ),
        )
        val conflict = runCatching {
            client().updateProfile(
                connection(),
                "prof-1",
                ProfileWriteRequest(
                    name = "Stale",
                    intendedUse = "",
                    prompt = "p",
                    modelAlias = "kimi",
                    effort = "",
                    revision = 1,
                ),
            )
        }.exceptionOrNull()
        assertTrue(conflict is ServerException)
        assertEquals(409, (conflict as ServerException).status)
        assertEquals("revision_conflict", conflict.code)
        assertEquals("Profile revision changed", conflict.message)
        server.takeRequest()

        server.enqueue(
            MockResponse().setBody(
                profileJson(id = "prof-1", revision = 3, archived = true),
            ),
        )
        val archived = client().archiveProfile(connection(), "prof-1", revision = 2)
        assertTrue(archived.archived)
        assertEquals(3, archived.revision)
        val archiveRequest = server.takeRequest()
        assertEquals("DELETE", archiveRequest.method)
        assertEquals("/v1/profiles/prof-1?revision=2", archiveRequest.path)
        val archiveBody = ServerJson.parseToJsonElement(archiveRequest.body.readUtf8()).jsonObject
        assertEquals(2, archiveBody["revision"]!!.jsonPrimitive.intOrNull)

        server.enqueue(
            MockResponse().setBody(
                """{"profiles":[${profileJson(id = "prof-1", revision = 3, archived = true)}]}""",
            ),
        )
        val profiles = client().getProfiles(connection())
        assertTrue(profiles.single().archived)
        assertEquals("/v1/profiles", server.takeRequest().path)
    }

    @Test
    fun workerEndpointsUseTopLevelWorkerAndPersistentRequestIds() = runTest {
        server.enqueue(MockResponse().setResponseCode(201).setBody(workerJson("w1", "queued")))
        val created = client().createWorker(
            connection(),
            WorkerCreateRequest(
                requestId = "req-create",
                projectId = "p1",
                profileId = "prof-1",
                modelAlias = "kimi",
                effort = "high",
                brief = "Fix the bug",
            ),
        )
        assertEquals("w1", created.id)
        assertEquals("Builder", created.name)
        assertEquals(Instant.parse("2026-06-25T00:00:00Z").toEpochMilli(), created.createdAt)
        assertEquals(listOf("app/src/Main.kt"), created.changedPaths)
        assertEquals(listOf("unit"), created.testEvidence)
        val createRequest = server.takeRequest()
        assertEquals("POST", createRequest.method)
        assertEquals("/v1/workers", createRequest.path)
        val createBody = ServerJson.parseToJsonElement(createRequest.body.readUtf8()).jsonObject
        assertEquals("req-create", createBody["requestId"]!!.jsonPrimitive.content)
        assertEquals("p1", createBody["projectId"]!!.jsonPrimitive.content)
        assertEquals("prof-1", createBody["profileId"]!!.jsonPrimitive.content)
        assertEquals("kimi", createBody["modelAlias"]!!.jsonPrimitive.content)
        assertEquals("high", createBody["effort"]!!.jsonPrimitive.content)
        assertEquals("Fix the bug", createBody["brief"]!!.jsonPrimitive.content)

        server.enqueue(MockResponse().setBody(workerJson("w1", "running")))
        val steered = client().steerWorker(connection(), "w1", "req-steer", "Try again")
        assertEquals("running", steered.status)
        val steerRequest = server.takeRequest()
        assertEquals("/v1/workers/w1/steer", steerRequest.path)
        val steerBody = ServerJson.parseToJsonElement(steerRequest.body.readUtf8()).jsonObject
        assertEquals("req-steer", steerBody["requestId"]!!.jsonPrimitive.content)
        assertEquals("Try again", steerBody["message"]!!.jsonPrimitive.content)

        server.enqueue(MockResponse().setBody(workerJson("w1", "cancelled")))
        val aborted = client().abortWorker(connection(), "w1", "req-abort")
        assertEquals("cancelled", aborted.status)
        val abortRequest = server.takeRequest()
        assertEquals("/v1/workers/w1/abort", abortRequest.path)
        val abortBody = ServerJson.parseToJsonElement(abortRequest.body.readUtf8()).jsonObject
        assertEquals("req-abort", abortBody["requestId"]!!.jsonPrimitive.content)

        server.enqueue(MockResponse().setBody("""{"workers":[${workerJson("w1", "idle")}]}"""))
        assertEquals("idle", client().getWorkers(connection()).single().status)
        assertEquals("/v1/workers", server.takeRequest().path)

        server.enqueue(MockResponse().setBody(workerJson("w1", "idle")))
        assertEquals("w1", client().getWorker(connection(), "w1").id)
        assertEquals("/v1/workers/w1", server.takeRequest().path)
    }

    @Test
    fun projectReadAndEventsUseContractBodiesQueriesAndAuth() = runTest {
        server.enqueue(
            MockResponse().setBody("""{"content":"line1\nline2","truncated":false,"path":"README.md"}"""),
        )
        val read = client().readProject(connection(), "p1", "README.md", offset = 2, limit = 50)
        assertEquals("line1\nline2", read["content"]!!.jsonPrimitive.content)
        val readRequest = server.takeRequest()
        assertEquals("POST", readRequest.method)
        assertEquals("/v1/projects/read", readRequest.path)
        assertEquals("Bearer device-token", readRequest.getHeader("Authorization"))
        val readBody = ServerJson.parseToJsonElement(readRequest.body.readUtf8()).jsonObject
        assertEquals("p1", readBody["projectId"]!!.jsonPrimitive.content)
        assertEquals("README.md", readBody["path"]!!.jsonPrimitive.content)
        assertEquals(2, readBody["offset"]!!.jsonPrimitive.intOrNull)
        assertEquals(50, readBody["limit"]!!.jsonPrimitive.intOrNull)

        server.enqueue(
            MockResponse().setBody("""{"epoch":"e1","headSeq":0,"reset":false,"snapshot":null,"events":[]}"""),
        )
        val events = client().getEvents(connection(), afterSeq = 7, epoch = "e1", limit = 25)
        assertEquals("e1", events["epoch"]!!.jsonPrimitive.content)
        val eventsRequest = server.takeRequest()
        assertEquals("GET", eventsRequest.method)
        assertTrue(eventsRequest.path!!.startsWith("/v1/events?"))
        assertTrue(eventsRequest.path!!.contains("after=7"))
        assertTrue(eventsRequest.path!!.contains("epoch=e1"))
        assertTrue(eventsRequest.path!!.contains("limit=25"))
        assertEquals("Bearer device-token", eventsRequest.getHeader("Authorization"))
    }

    @Test
    fun workerSteerTransportRetryReusesSamePersistentRequestId() = runTest {
        server.enqueue(MockResponse().setSocketPolicy(SocketPolicy.DISCONNECT_AFTER_REQUEST))
        server.enqueue(MockResponse().setBody(workerJson("w1", "running")))
        val result = client(attempts = 3).steerWorker(connection(), "w1", "stable-request-id", "go")
        assertEquals("running", result.status)
        assertEquals(2, server.requestCount)
        val first = ServerJson.parseToJsonElement(server.takeRequest().body.readUtf8()).jsonObject
        val second = ServerJson.parseToJsonElement(server.takeRequest().body.readUtf8()).jsonObject
        assertEquals("stable-request-id", first["requestId"]!!.jsonPrimitive.content)
        assertEquals("stable-request-id", second["requestId"]!!.jsonPrimitive.content)
    }

    @Test
    fun httpsCollabOriginsAreRejectedWithoutSilentUpgrade() = runTest {
        val httpsOrigin = "https://localhost:${server.port}"
        val qr = QrPayload(origin = httpsOrigin, code = "one-time", name = "TLS Server")
        val pairError = runCatching { client().pair(qr, "Pixel 9") }.exceptionOrNull()
        assertTrue(pairError is QrFormatException)
        assertEquals(0, server.requestCount)

        val tlsConnection = connection(origin = httpsOrigin)
        val projectsError = runCatching { client().getProjects(tlsConnection) }.exceptionOrNull()
        assertTrue(projectsError is QrFormatException)
        assertThrows(QrFormatException::class.java) {
            client().openEventsSocket(
                tlsConnection,
                afterSeq = 0,
                epoch = null,
                listener = object : EventSocketListener {
                    override fun onMessage(text: String) = Unit
                    override fun onFailure(error: Throwable) = Unit
                },
            )
        }
        assertThrows(QrFormatException::class.java) {
            HttpServerClient.buildClient(httpsOrigin)
        }
        assertThrows(QrFormatException::class.java) {
            HttpServerClient.buildClient(httpsOrigin, webSocket = true)
        }
    }

    @Test
    fun websocketUsesPlainWsOriginPathQueryBearerAndReplaysEvents() = runTest {
        val received = mutableListOf<String>()
        val failure = AtomicReference<Throwable?>(null)
        val messagesDelivered = CountDownLatch(1)
        server.enqueue(
            MockResponse().withWebSocketUpgrade(
                object : WebSocketListener() {
                    override fun onOpen(webSocket: WebSocket, response: Response) {
                        webSocket.send("""{"type":"ready","epoch":"e1","headSeq":0,"reset":false}""")
                        webSocket.send(
                            """{"type":"event","event":{"epoch":"e1","seq":1,"type":"worker.created","workerId":"w1","occurredAt":"2026-12-26T00:00:00Z","data":{"status":"queued"}}}""",
                        )
                    }

                    override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
                        webSocket.close(code, reason)
                    }
                },
            ),
        )
        val handle = client().openEventsSocket(
            connection = connection(),
            afterSeq = 7,
            epoch = "e1",
            listener = object : EventSocketListener {
                override fun onMessage(text: String) {
                    synchronized(received) {
                        received += text
                        if (received.size == 2) messagesDelivered.countDown()
                    }
                }

                override fun onFailure(error: Throwable) {
                    failure.set(error)
                    messagesDelivered.countDown()
                }
            },
        )
        assertTrue("WS event frames were not delivered", messagesDelivered.await(5, TimeUnit.SECONDS))
        assertNull("WebSocket failure: ${failure.get()}", failure.get())
        assertEquals(2, received.size)
        assertTrue(received[0].contains("\"type\":\"ready\""))
        assertTrue(received[1].contains("\"type\":\"event\""))
        assertTrue(received[1].contains("\"seq\":1"))

        val request = server.takeRequest(5, TimeUnit.SECONDS)
        assertTrue("WS upgrade request was not received", request != null)
        assertEquals("GET", request!!.method)
        assertEquals("/v1/ws?after=7&epoch=e1", request.path)
        assertEquals("Bearer device-token", request.getHeader("Authorization"))
        assertEquals("websocket", request.getHeader("Upgrade")?.lowercase())
        handle.close()
    }

    @Test
    fun websocketClientUsesLongLivedTimeoutsAndPingWhileHttpKeepsReadTimeout() {
        val http = HttpServerClient.buildClient(originFor())
        val ws = HttpServerClient.buildClient(originFor(), webSocket = true)
        assertEquals(30_000, http.readTimeoutMillis)
        assertEquals(0, http.pingIntervalMillis)
        assertEquals(60_000, http.callTimeoutMillis)
        assertEquals(0, ws.readTimeoutMillis)
        assertEquals(15_000, ws.pingIntervalMillis)
        assertEquals(0, ws.callTimeoutMillis)
    }

    private fun profileJson(
        id: String,
        revision: Int,
        archived: Boolean = false,
    ): String = """{"id":"$id","slug":"builder","name":"Builder","intendedUse":"Write code","prompt":"Do it","modelAlias":"kimi","effort":"high","revision":$revision,"archived":$archived}"""

    private fun workerJson(id: String, status: String): String =
        """{"id":"$id","projectId":"p1","profileId":"prof-1","profileRevision":1,"name":"Builder","modelAlias":"kimi","modelName":"Kimi K2","effort":"high","brief":"Fix the bug","status":"$status","currentActivity":"Editing","turn":1,"createdAt":"2026-06-25T00:00:00Z","updatedAt":"2026-06-25T00:01:00Z","result":"","error":"","changedPaths":["app/src/Main.kt"],"testEvidence":["unit"]}"""

}
