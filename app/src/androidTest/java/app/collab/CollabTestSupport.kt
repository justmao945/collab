package app.collab

import android.os.Build
import android.os.ParcelFileDescriptor
import android.os.SystemClock
import androidx.test.platform.app.InstrumentationRegistry
import app.collab.model.ModelCompletion
import app.collab.model.ModelDelta
import app.collab.model.NodeAgent
import app.collab.model.NodeConnection
import app.collab.model.NodeEndpoint
import app.collab.model.NodeAgentDetail
import app.collab.model.NodeInfo
import app.collab.model.NodeProvider
import app.collab.model.PairedNode
import app.collab.model.ProjectInfo
import app.collab.model.ProjectSearchRequest
import app.collab.model.ProjectSearchResult
import app.collab.model.ToolSpec
import app.collab.model.WorkerCreateRequest
import app.collab.model.WorkerResult
import app.collab.model.WorkerSummary
import app.collab.net.DirectorGateway
import app.collab.net.NodeException
import app.collab.net.NodeGateway
import app.collab.net.NodeTransportException
import app.collab.net.QrPayload
import app.collab.net.WorkerPage
import app.collab.provider.ProviderUsage
import app.collab.provider.ProviderUsageLimit
import java.security.MessageDigest
import java.util.Collections
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.Assert.assertTrue

object CollabTestSupport {
    const val PACKAGE_NAME = "app.collab"
    const val TEST_KEY = "AQEBAQEBAQEBAQEBAQEBAQEBAQEBAQEBAQEBAQEBAQE="
    const val TEST_NODE_ID = "node-test"
    const val TEST_DEVICE_ID = "device-ui"
    const val TEST_TOKEN = "token-ui"
    val TEST_ENDPOINT = NodeEndpoint(NodeEndpoint.TYPE_LAN, "ws://10.0.2.2:7443")

    fun app(): CollabApplication =
        InstrumentationRegistry.getInstrumentation().targetContext.applicationContext
            as CollabApplication

    fun shell(command: String): String {
        val automation = InstrumentationRegistry.getInstrumentation().uiAutomation
        val descriptor = automation.executeShellCommand(command)
        return ParcelFileDescriptor.AutoCloseInputStream(descriptor).use { stream ->
            stream.readBytes().toString(Charsets.UTF_8)
        }
    }

    fun grantPermissions() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            shell("pm grant $PACKAGE_NAME android.permission.POST_NOTIFICATIONS")
        }
        shell("pm grant $PACKAGE_NAME android.permission.CAMERA")
    }

    fun onMain(block: () -> Unit) {
        InstrumentationRegistry.getInstrumentation().runOnMainSync(block)
    }

    fun waitFor(
        description: String,
        timeoutMs: Long = 20_000L,
        condition: () -> Boolean,
    ) {
        val deadline = SystemClock.uptimeMillis() + timeoutMs
        while (SystemClock.uptimeMillis() < deadline) {
            if (condition()) return
            SystemClock.sleep(50L)
        }
        assertTrue("Timed out waiting for $description", condition())
    }

    fun pairedNode(
        nodeId: String = TEST_NODE_ID,
        nodeName: String = "Test Node",
        deviceId: String = TEST_DEVICE_ID,
        token: String = TEST_TOKEN,
        endpoints: List<NodeEndpoint> = listOf(TEST_ENDPOINT),
    ): PairedNode = PairedNode(
        nodeId = nodeId,
        nodeName = nodeName,
        key = TEST_KEY,
        endpoints = endpoints,
        deviceId = deviceId,
        token = token,
        pairedAt = 100L,
    )

    fun qrPayload(
        nodeId: String = TEST_NODE_ID,
        name: String = "Test Node",
        code: String = "fresh-one-time",
        endpoints: List<NodeEndpoint> = listOf(TEST_ENDPOINT),
    ): String {
        val endpointJson = endpoints.joinToString(",") { """{"type":"${it.type}","url":"${it.url}"}""" }
        return """{"v":2,"nodeId":"$nodeId","name":"$name","key":"$TEST_KEY","endpoints":[$endpointJson],"code":"$code"}"""
    }

    fun setNightMode(mode: String) {
        shell("cmd uimode night $mode")
        waitFor("night mode $mode applied") {
            shell("cmd uimode night").lowercase().contains(mode)
        }
        SystemClock.sleep(1200)
    }

    fun screenshotPixel(xFraction: Float, yFraction: Float): Int {
        val bitmap = InstrumentationRegistry.getInstrumentation().uiAutomation.takeScreenshot()
        val x = (bitmap.width * xFraction).toInt().coerceIn(0, bitmap.width - 1)
        val y = (bitmap.height * yFraction).toInt().coerceIn(0, bitmap.height - 1)
        return bitmap.getPixel(x, y)
    }

    fun luminance(color: Int): Int {
        val red = (color shr 16) and 0xFF
        val green = (color shr 8) and 0xFF
        val blue = color and 0xFF
        return (299 * red + 587 * green + 114 * blue) / 1000
    }
}

class FakeUiKimiGateway(
    private val scripted: MutableList<ModelCompletion> = Collections.synchronizedList(mutableListOf()),
) : DirectorGateway {
    val providerUsageCalls: MutableList<Pair<String, String>> =
        Collections.synchronizedList(mutableListOf())

    @Volatile
    var providerUsageResponder: (String, String) -> ProviderUsage = { _, _ ->
        ProviderUsage(
            listOf(ProviderUsageLimit("rolling", "ok", 25.0, "2026-12-27T10:00:00Z")),
        )
    }

    fun enqueue(completion: ModelCompletion) {
        scripted += completion
    }

    override suspend fun streamChat(
        providerId: String,
        modelId: String,
        apiKey: String,
        sessionId: String,
        messages: JsonArray,
        tools: List<ToolSpec>,
        reasoningEffort: String,
        onDelta: (ModelDelta) -> Unit,
    ): ModelCompletion {
        val next = synchronized(scripted) {
            if (scripted.isNotEmpty()) scripted.removeAt(0) else null
        } ?: return ModelCompletion(
            content = "ok",
            reasoning = null,
            toolCalls = emptyList(),
            usage = null,
            finishReason = "stop",
        )
        next.reasoning?.let { onDelta(ModelDelta(reasoning = it)) }
        next.content?.let { onDelta(ModelDelta(content = it)) }
        if (next.toolCalls.isNotEmpty()) onDelta(ModelDelta(toolCallsChanged = true))
        return next
    }

    override suspend fun webSearch(
        providerId: String,
        apiKey: String,
        query: String,
        count: Int,
        needContent: Boolean,
    ): String = """{"search_results":[]}"""

    override suspend fun fetch(providerId: String, apiKey: String, url: String): String =
        """{"content":""}"""

    override suspend fun testApiKey(providerId: String, apiKey: String, sessionId: String) = Unit

    override suspend fun providerUsage(providerId: String, apiKey: String): ProviderUsage {
        providerUsageCalls += providerId to apiKey
        return providerUsageResponder(providerId, apiKey)
    }
}


class FakeUiNodeGateway : NodeGateway {
    val calls: MutableList<String> = Collections.synchronizedList(mutableListOf())
    val steerCalls: MutableList<Triple<String, String, String>> = Collections.synchronizedList(mutableListOf())
    val abortCalls: MutableList<Pair<String, String>> = Collections.synchronizedList(mutableListOf())
    val steerAttempts: MutableList<Triple<String, String, String>> = Collections.synchronizedList(mutableListOf())
    val abortAttempts: MutableList<Pair<String, String>> = Collections.synchronizedList(mutableListOf())
    val createWorkerRequests: MutableList<WorkerCreateRequest> =
        Collections.synchronizedList(mutableListOf())

    @Volatile
    var steerFailuresRemaining: Int = 0

    @Volatile
    var abortFailuresRemaining: Int = 0

    @Volatile
    var projects: List<ProjectInfo> = emptyList()

    @Volatile
    var agents: List<NodeAgent> = emptyList()

    @Volatile
    var agentDetails: Map<String, NodeAgentDetail> = emptyMap()

    @Volatile
    var workers: List<WorkerSummary> = emptyList()

    @Volatile
    var providers: List<NodeProvider> = emptyList()

    @Volatile
    var nodeInfo: NodeInfo = NodeInfo(
        nodeId = CollabTestSupport.TEST_NODE_ID,
        nodeName = "Test Node",
        version = "0.2.0",
        startedAt = "2026-01-01T00:00:00Z",
    )

    /** Optional per-node overrides keyed by connection nodeId for multi-node tests. */
    @Volatile
    var nodeInfosByNode: Map<String, NodeInfo> = emptyMap()

    @Volatile
    var projectsByNode: Map<String, List<ProjectInfo>> = emptyMap()

    @Volatile
    var agentsByNode: Map<String, List<NodeAgent>> = emptyMap()

    @Volatile
    var agentDetailsByNode: Map<String, Map<String, NodeAgentDetail>> = emptyMap()

    @Volatile
    var getNodeFailure: Throwable? = null

    @Volatile
    var pairFailure: Throwable? = null

    @Volatile
    var getNodeOverride: ((NodeConnection) -> NodeInfo)? = null

    override suspend fun pair(qr: QrPayload, endpoint: NodeEndpoint, deviceName: String): NodeConnection {
        calls += "pair:${qr.nodeId}:${endpoint.url}"
        pairFailure?.let { throw it }
        return NodeConnection(
            nodeId = qr.nodeId,
            nodeName = qr.name,
            deviceId = CollabTestSupport.TEST_DEVICE_ID,
            token = CollabTestSupport.TEST_TOKEN,
            key = qr.key,
            endpoint = endpoint,
        )
    }

    override suspend fun getNode(connection: NodeConnection): NodeInfo {
        calls += "getNode:${connection.nodeId}"
        getNodeFailure?.let { throw it }
        nodeInfosByNode[connection.nodeId]?.let { return it }
        return getNodeOverride?.invoke(connection) ?: nodeInfo
    }

    override suspend fun getProjects(connection: NodeConnection): List<ProjectInfo> {
        calls += "getProjects"
        return projectsByNode[connection.nodeId] ?: projects
    }

    override suspend fun getAgents(connection: NodeConnection): List<NodeAgent> {
        calls += "getAgents"
        return agentsByNode[connection.nodeId] ?: agents
    }

    override suspend fun getAgent(connection: NodeConnection, id: String): NodeAgentDetail {
        calls += "getAgent:$id"
        return agentDetailsByNode[connection.nodeId]?.get(id)
            ?: agentDetails[id]
            ?: throw NodeException(404, "not_found", "Unknown child agent: $id")
    }

    override suspend fun getProviders(connection: NodeConnection): List<NodeProvider> {
        calls += "getProviders"
        return providers
    }

    override suspend fun getWorkers(
        connection: NodeConnection,
        activeOnly: Boolean,
        after: String?,
        limit: Int,
    ): WorkerPage {
        calls += "getWorkers:$activeOnly:$after:$limit"
        return WorkerPage(workers, "")
    }

    override suspend fun getWorker(connection: NodeConnection, id: String): WorkerSummary {
        calls += "getWorker:$id"
        return workers.firstOrNull { it.id == id } ?: WorkerSummary(id = id, title = "")
    }

    override suspend fun getWorkerResult(connection: NodeConnection, id: String): WorkerResult {
        calls += "getWorkerResult:$id"
        throw NodeException(404, "not_found", "No result for worker $id")
    }

    @Volatile
    var resources: List<app.collab.model.ResourceItem> = emptyList()

    @Volatile
    var resourceFiles: Map<String, ByteArray> = emptyMap()

    @Volatile
    var resourceSubfiles: Map<Pair<String, String>, ByteArray> = emptyMap()

    override suspend fun listResources(
        connection: NodeConnection,
        request: app.collab.model.ResourceListRequest,
    ): app.collab.model.ResourcePage {
        val filtered = resources.filter {
            (request.workerId == null || it.workerId == request.workerId) &&
                (request.projectId == null || it.projectId == request.projectId) &&
                it.nodeId == connection.nodeId
        }
        val start = request.cursor?.let { c -> filtered.indexOfFirst { it.id == c } + 1 } ?: 0
        val page = filtered.drop(start.coerceAtMost(filtered.size)).take(request.limit)
        val next = if (start + page.size < filtered.size && page.isNotEmpty()) page.last().id else ""
        return app.collab.model.ResourcePage(page, next)
    }

    override suspend fun readResource(
        connection: NodeConnection,
        id: String,
        path: String?,
        offset: Long,
        length: Int,
    ): app.collab.model.ResourceContent {
        val bytes = (if (path != null) resourceSubfiles[id to path] else resourceFiles[id])
            ?: throw NodeException(404, "resource_not_found", "no such resource")
        val from = offset.coerceIn(0, bytes.size.toLong()).toInt()
        val to = (from + minOf(length, 1024 * 1024)).coerceAtMost(bytes.size)
        val slice = bytes.copyOfRange(from, to)
        val mime = if (path != null) {
            when {
                path.endsWith(".css") -> "text/css"
                path.endsWith(".js") || path.endsWith(".mjs") -> "text/javascript"
                path.endsWith(".png") -> "image/png"
                else -> "application/octet-stream"
            }
        } else {
            resources.firstOrNull { it.id == id }?.mime ?: "application/octet-stream"
        }
        return app.collab.model.ResourceContent(
            id = id,
            mime = mime,
            offset = from.toLong(),
            nextOffset = to.toLong(),
            eof = to >= bytes.size,
            totalSize = bytes.size.toLong(),
            sha256 = MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) },
            dataBase64 = java.util.Base64.getEncoder().encodeToString(slice),
        )
    }

    override suspend fun projectSearch(
        connection: NodeConnection,
        request: ProjectSearchRequest,
    ): ProjectSearchResult {
        calls += "projectSearch:${request.query}"
        return ProjectSearchResult()
    }

    override suspend fun createWorker(
        connection: NodeConnection,
        request: WorkerCreateRequest,
    ): WorkerSummary {
        calls += "createWorker:${request.requestId}"
        createWorkerRequests += request
        val worker = WorkerSummary(
            id = "worker-${request.requestId.take(8)}",
            name = "Worker",
            title = request.title,
            projectId = request.projectId,
            profileId = request.profileId,
            status = "queued",
            createdAt = 1000,
            updatedAt = 1000,
        )
        workers = workers + worker
        return worker
    }

    override suspend fun steerWorker(
        connection: NodeConnection,
        workerId: String,
        requestId: String,
        message: String,
    ): WorkerSummary {
        steerAttempts += Triple(workerId, requestId, message)
        if (steerFailuresRemaining > 0) {
            steerFailuresRemaining--
            throw NodeTransportException("simulated transport failure")
        }
        calls += "steerWorker:$workerId"
        steerCalls += Triple(workerId, requestId, message)
        val existing = workers.firstOrNull { it.id == workerId } ?: WorkerSummary(id = workerId, title = "")
        val updated = existing.copy(
            status = "running",
            currentActivity = message,
            updatedAt = existing.updatedAt + 10,
        )
        workers = workers.map { if (it.id == workerId) updated else it }
        return updated
    }

    override suspend fun abortWorker(
        connection: NodeConnection,
        workerId: String,
        requestId: String,
    ): WorkerSummary {
        abortAttempts += workerId to requestId
        if (abortFailuresRemaining > 0) {
            abortFailuresRemaining--
            throw NodeTransportException("simulated transport failure")
        }
        calls += "abortWorker:$workerId"
        abortCalls += workerId to requestId
        val existing = workers.firstOrNull { it.id == workerId } ?: WorkerSummary(id = workerId)
        val updated = existing.copy(status = "cancelled", updatedAt = existing.updatedAt + 20)
        workers = workers.map { if (it.id == workerId) updated else it }
        return updated
    }
}
