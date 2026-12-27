package app.collab

import android.app.Activity
import androidx.activity.ComponentActivity
import android.app.Application
import android.os.Build
import android.os.ParcelFileDescriptor
import android.os.SystemClock
import androidx.lifecycle.ViewModelProvider
import androidx.test.platform.app.InstrumentationRegistry
import app.collab.model.ChildProfile
import app.collab.model.ModelCompletion
import app.collab.model.ModelDelta
import app.collab.model.ModelInfo
import app.collab.model.ModelWriteRequest
import app.collab.model.NodeDevice
import app.collab.model.NodeLogEntry
import app.collab.model.NodeModel
import app.collab.model.NodeProvider
import app.collab.model.NodeSettings
import app.collab.model.NodeSettingsWriteRequest
import app.collab.model.PairedNode
import app.collab.model.ProfileWriteRequest
import app.collab.model.ProjectDetail
import app.collab.model.ProjectInfo
import app.collab.model.ProjectWriteRequest
import app.collab.model.ToolSpec
import app.collab.model.WorkerCreateRequest
import app.collab.model.WorkerSnapshot
import app.collab.net.EventSocketHandle
import app.collab.net.EventSocketListener
import app.collab.net.DirectorGateway
import app.collab.net.QrPayload
import app.collab.net.NodeConnection
import app.collab.net.NodeException
import app.collab.net.NodeGateway
import app.collab.net.NodeTransportException
import app.collab.provider.ProviderUsage
import app.collab.provider.ProviderUsageLimit
import java.util.Collections
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.Assert.assertTrue

object CollabTestSupport {
    const val PACKAGE_NAME = "app.collab"
    const val TEST_ORIGIN = "http://10.0.2.2:7443"
    const val TEST_DEVICE_ID = "device-ui"
    const val TEST_TOKEN = "token-ui"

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

    fun viewModelOf(activity: ComponentActivity): CollabViewModel {
        val ref = java.util.concurrent.atomic.AtomicReference<CollabViewModel>()
        onMain {
            ref.set(ViewModelProvider(activity)[CollabViewModel::class.java])
        }
        return requireNotNull(ref.get())
    }

    fun pairedNode(): PairedNode = PairedNode(
        origin = TEST_ORIGIN,
        nodeName = "Test Node",
        deviceId = TEST_DEVICE_ID,
        token = TEST_TOKEN,
        pairedAt = 100L,
    )

    fun setNightMode(mode: String) {
        shell("cmd uimode night $mode")
        waitFor("night mode $mode applied") {
            shell("cmd uimode night").lowercase().contains(mode)
        }
        SystemClock.sleep(1200)
    }

    fun isNight(activity: Activity): Boolean =
        (activity.resources.configuration.uiMode and 0x30) == 0x20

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
    val profileWrites: MutableList<ProfileWriteRequest> = Collections.synchronizedList(mutableListOf())
    val providerKeySaves: MutableList<String> = Collections.synchronizedList(mutableListOf())
    val providerKeyClears: MutableList<String> = Collections.synchronizedList(mutableListOf())
    val nodeSettingsWrites: MutableList<NodeSettingsWriteRequest> =
        Collections.synchronizedList(mutableListOf())
    val projectCreates: MutableList<ProjectWriteRequest> =
        Collections.synchronizedList(mutableListOf())
    val projectUpdates: MutableList<Pair<String, ProjectWriteRequest>> =
        Collections.synchronizedList(mutableListOf())
    val projectDeletes: MutableList<Pair<String, Int>> =
        Collections.synchronizedList(mutableListOf())
    val modelCreates: MutableList<ModelWriteRequest> =
        Collections.synchronizedList(mutableListOf())
    val modelUpdates: MutableList<Pair<String, ModelWriteRequest>> =
        Collections.synchronizedList(mutableListOf())
    val modelDeletes: MutableList<Pair<String, Int>> =
        Collections.synchronizedList(mutableListOf())

    @Volatile
    var steerFailuresRemaining: Int = 0

    @Volatile
    var abortFailuresRemaining: Int = 0

    @Volatile
    var profileConflictsRemaining: Int = 0

    @Volatile
    var projects: List<ProjectInfo> = emptyList()

    @Volatile
    var models: List<ModelInfo> = emptyList()

    @Volatile
    var profiles: List<ChildProfile> = emptyList()

    @Volatile
    var workers: List<WorkerSnapshot> = emptyList()

    @Volatile
    var projectDetails: List<ProjectDetail> = emptyList()

    @Volatile
    var nodeModels: List<NodeModel> = emptyList()

    @Volatile
    var nodeSettings: NodeSettings = NodeSettings(
        nodeName = "Test Node",
        publicOrigin = CollabTestSupport.TEST_ORIGIN,
        revision = 1,
    )

    @Volatile
    var providers: List<NodeProvider> = emptyList()

    @Volatile
    var devices: List<NodeDevice> = emptyList()

    @Volatile
    var logs: List<NodeLogEntry> = emptyList()

    @Volatile
    var nodeSettingsConflictsRemaining: Int = 0

    @Volatile
    var projectConflictsRemaining: Int = 0

    @Volatile
    var modelConflictsRemaining: Int = 0

    override suspend fun pair(qr: QrPayload, deviceName: String): NodeConnection {
        calls += "pair"
        return NodeConnection(qr.origin, qr.name ?: "Test", "device-ui", "token-ui")
    }

    override suspend fun getProjects(connection: NodeConnection): List<ProjectInfo> {
        calls += "getProjects"
        return projects
    }

    override suspend fun getProjectDetails(connection: NodeConnection): List<ProjectDetail> {
        calls += "getProjectDetails"
        return projectDetails
    }

    override suspend fun getProjectDetail(connection: NodeConnection, id: String): ProjectDetail {
        calls += "getProjectDetail:$id"
        return projectDetails.firstOrNull { it.id == id }
            ?: throw NodeException(404, "project_not_found", "project not found")
    }

    override suspend fun createProject(
        connection: NodeConnection,
        draft: ProjectWriteRequest,
    ): ProjectDetail {
        projectCreates += draft
        calls += "createProject:${draft.id}"
        val created = ProjectDetail(
            id = draft.id.orEmpty(),
            name = draft.name,
            root = draft.root,
            maxWorkers = draft.maxWorkers,
            activeWorkers = 0,
            revision = 1,
        )
        projectDetails = projectDetails + created
        projects = projects + ProjectInfo(created.id, created.name)
        return created
    }

    override suspend fun updateProject(
        connection: NodeConnection,
        id: String,
        draft: ProjectWriteRequest,
    ): ProjectDetail {
        projectUpdates += id to draft
        calls += "updateProject:$id:${draft.revision}"
        val existing = projectDetails.firstOrNull { it.id == id }
            ?: throw NodeException(404, "project_not_found", "project not found")
        if (projectConflictsRemaining > 0) {
            projectConflictsRemaining--
            projectDetails = projectDetails.map {
                if (it.id == id) it.copy(revision = it.revision + 1) else it
            }
            throw NodeException(409, "revision_conflict", "project revision is stale")
        }
        if (draft.revision != null && draft.revision != existing.revision) {
            throw NodeException(409, "revision_conflict", "project revision is stale")
        }
        val updated = existing.copy(
            name = draft.name,
            root = draft.root,
            maxWorkers = draft.maxWorkers,
            revision = existing.revision + 1,
        )
        projectDetails = projectDetails.map { if (it.id == id) updated else it }
        projects = projects.map { if (it.id == id) ProjectInfo(id, updated.name) else it }
        return updated
    }

    override suspend fun deleteProject(connection: NodeConnection, id: String, revision: Int) {
        projectDeletes += id to revision
        calls += "deleteProject:$id:$revision"
        val existing = projectDetails.firstOrNull { it.id == id }
            ?: throw NodeException(404, "project_not_found", "project not found")
        if (revision != existing.revision) {
            throw NodeException(409, "revision_conflict", "project revision is stale")
        }
        projectDetails = projectDetails.filterNot { it.id == id }
        projects = projects.filterNot { it.id == id }
    }

    override suspend fun getNodeSettings(connection: NodeConnection): NodeSettings {
        calls += "getNodeSettings"
        return nodeSettings
    }

    override suspend fun updateNodeSettings(
        connection: NodeConnection,
        request: NodeSettingsWriteRequest,
    ): NodeSettings {
        nodeSettingsWrites += request
        calls += "updateNodeSettings:${request.revision}"
        if (nodeSettingsConflictsRemaining > 0) {
            nodeSettingsConflictsRemaining--
            nodeSettings = nodeSettings.copy(revision = nodeSettings.revision + 1)
            throw NodeException(409, "revision_conflict", "settings revision is stale")
        }
        if (request.revision != nodeSettings.revision) {
            throw NodeException(409, "revision_conflict", "settings revision is stale")
        }
        nodeSettings = nodeSettings.copy(
            nodeName = request.nodeName,
            publicOrigin = request.publicOrigin,
            limits = request.limits,
            revision = request.revision + 1,
        )
        return nodeSettings
    }

    override suspend fun readProject(
        connection: NodeConnection,
        projectId: String,
        path: String,
        offset: Int,
        limit: Int,
    ): JsonObject = JsonObject(emptyMap())

    override suspend fun getModels(connection: NodeConnection): List<ModelInfo> {
        calls += "getModels"
        return models
    }

    override suspend fun getModelDetails(connection: NodeConnection): List<NodeModel> {
        calls += "getModelDetails"
        return nodeModels
    }

    override suspend fun getModelDetail(connection: NodeConnection, alias: String): NodeModel {
        calls += "getModelDetail:$alias"
        return nodeModels.firstOrNull { it.alias == alias }
            ?: throw NodeException(404, "model_not_found", "model not found")
    }

    override suspend fun createModel(
        connection: NodeConnection,
        draft: ModelWriteRequest,
    ): NodeModel {
        modelCreates += draft
        calls += "createModel:${draft.alias}"
        val created = NodeModel(
            alias = draft.alias.orEmpty(),
            name = draft.name,
            provider = draft.provider,
            modelId = draft.modelId,
            efforts = draft.efforts,
            defaultEffort = draft.defaultEffort,
            revision = 1,
        )
        nodeModels = nodeModels + created
        return created
    }

    override suspend fun updateModel(
        connection: NodeConnection,
        alias: String,
        draft: ModelWriteRequest,
    ): NodeModel {
        modelUpdates += alias to draft
        calls += "updateModel:$alias:${draft.revision}"
        val existing = nodeModels.firstOrNull { it.alias == alias }
            ?: throw NodeException(404, "model_not_found", "model not found")
        if (modelConflictsRemaining > 0) {
            modelConflictsRemaining--
            nodeModels = nodeModels.map {
                if (it.alias == alias) it.copy(revision = it.revision + 1) else it
            }
            throw NodeException(409, "revision_conflict", "model revision is stale")
        }
        if (draft.revision != null && draft.revision != existing.revision) {
            throw NodeException(409, "revision_conflict", "model revision is stale")
        }
        val updated = existing.copy(
            name = draft.name,
            provider = draft.provider,
            modelId = draft.modelId,
            efforts = draft.efforts,
            defaultEffort = draft.defaultEffort,
            revision = existing.revision + 1,
        )
        nodeModels = nodeModels.map { if (it.alias == alias) updated else it }
        return updated
    }

    override suspend fun deleteModel(connection: NodeConnection, alias: String, revision: Int) {
        modelDeletes += alias to revision
        calls += "deleteModel:$alias:$revision"
        val existing = nodeModels.firstOrNull { it.alias == alias }
            ?: throw NodeException(404, "model_not_found", "model not found")
        if (revision != existing.revision) {
            throw NodeException(409, "revision_conflict", "model revision is stale")
        }
        nodeModels = nodeModels.filterNot { it.alias == alias }
    }

    override suspend fun getProfiles(connection: NodeConnection): List<ChildProfile> {
        calls += "getProfiles"
        return profiles
    }

    override suspend fun createProfile(
        connection: NodeConnection,
        draft: ProfileWriteRequest,
    ): ChildProfile {
        profileWrites += draft
        calls += "createProfile"
        val created = ChildProfile(
            id = "profile-new",
            slug = draft.slug ?: "new-profile",
            name = draft.name,
            intendedUse = draft.intendedUse,
            prompt = draft.prompt,
            modelAlias = draft.modelAlias,
            effort = draft.effort,
            revision = 1,
        )
        profiles = profiles + created
        return created
    }

    override suspend fun updateProfile(
        connection: NodeConnection,
        id: String,
        draft: ProfileWriteRequest,
    ): ChildProfile {
        profileWrites += draft
        calls += "updateProfile:$id:${draft.revision}"
        val existing = profiles.firstOrNull { it.id == id }
        if (profileConflictsRemaining > 0) {
            profileConflictsRemaining--
            if (existing != null) {
                profiles = profiles.map {
                    if (it.id == id) it.copy(revision = it.revision + 1) else it
                }
            }
            throw NodeException(409, "revision_conflict", "Profile revision changed")
        }
        val updated = (existing ?: ChildProfile(id = id)).copy(
            name = draft.name,
            intendedUse = draft.intendedUse,
            prompt = draft.prompt,
            modelAlias = draft.modelAlias,
            effort = draft.effort,
            revision = (draft.revision ?: 0) + 1,
        )
        profiles = profiles.map { if (it.id == id) updated else it }
        return updated
    }

    override suspend fun archiveProfile(
        connection: NodeConnection,
        id: String,
        revision: Int,
    ): ChildProfile {
        calls += "archiveProfile:$id:$revision"
        val existing = profiles.firstOrNull { it.id == id } ?: ChildProfile(id = id)
        val archived = existing.copy(archived = true, revision = revision + 1)
        profiles = profiles.map { if (it.id == id) archived else it }
        return archived
    }

    override suspend fun getProviders(connection: NodeConnection): List<NodeProvider> {
        calls += "getProviders"
        return providers
    }

    override suspend fun setProviderKey(
        connection: NodeConnection,
        id: String,
        apiKey: String,
    ): NodeProvider {
        providerKeySaves += id
        calls += "setProviderKey:$id"
        val existing = providers.firstOrNull { it.id == id }
            ?: NodeProvider(id = id, name = id, configured = false)
        val updated = existing.copy(configured = true)
        providers = providers.map { if (it.id == id) updated else it }.let {
            if (it.any { p -> p.id == id }) it else it + updated
        }
        return updated
    }

    override suspend fun clearProviderKey(connection: NodeConnection, id: String): NodeProvider {
        providerKeyClears += id
        calls += "clearProviderKey:$id"
        val existing = providers.firstOrNull { it.id == id }
            ?: NodeProvider(id = id, name = id, configured = false)
        val updated = existing.copy(configured = false)
        providers = providers.map { if (it.id == id) updated else it }.let {
            if (it.any { p -> p.id == id }) it else it + updated
        }
        return updated
    }

    override suspend fun getDevices(connection: NodeConnection): List<NodeDevice> {
        calls += "getDevices"
        return devices
    }

    override suspend fun getLogs(connection: NodeConnection, limit: Int): List<NodeLogEntry> {
        calls += "getLogs:$limit"
        return logs
    }

    override suspend fun getWorkers(connection: NodeConnection): List<WorkerSnapshot> {
        calls += "getWorkers"
        return workers
    }

    override suspend fun getWorker(connection: NodeConnection, id: String): WorkerSnapshot {
        calls += "getWorker:$id"
        return workers.firstOrNull { it.id == id } ?: WorkerSnapshot(id = id)
    }

    override suspend fun createWorker(
        connection: NodeConnection,
        request: WorkerCreateRequest,
    ): WorkerSnapshot {
        calls += "createWorker"
        val worker = WorkerSnapshot(
            id = "worker-${request.requestId.take(8)}",
            projectId = request.projectId,
            profileId = request.profileId,
            name = "Worker",
            brief = request.brief,
            status = "queued",
            modelAlias = request.modelAlias.orEmpty(),
            effort = request.effort.orEmpty(),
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
    ): WorkerSnapshot {
        steerAttempts += Triple(workerId, requestId, message)
        if (steerFailuresRemaining > 0) {
            steerFailuresRemaining--
            throw NodeTransportException("simulated transport failure")
        }
        calls += "steerWorker:$workerId"
        steerCalls += Triple(workerId, requestId, message)
        val existing = workers.firstOrNull { it.id == workerId } ?: WorkerSnapshot(id = workerId)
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
    ): WorkerSnapshot {
        abortAttempts += workerId to requestId
        if (abortFailuresRemaining > 0) {
            abortFailuresRemaining--
            throw NodeTransportException("simulated transport failure")
        }
        calls += "abortWorker:$workerId"
        abortCalls += workerId to requestId
        val existing = workers.firstOrNull { it.id == workerId } ?: WorkerSnapshot(id = workerId)
        val updated = existing.copy(status = "cancelled", updatedAt = existing.updatedAt + 20)
        workers = workers.map { if (it.id == workerId) updated else it }
        return updated
    }

    override suspend fun getEvents(
        connection: NodeConnection,
        afterSeq: Long,
        epoch: String?,
        limit: Int,
    ): JsonObject {
        calls += "getEvents:$afterSeq:$epoch:$limit"
        return buildJsonObject {
            put("epoch", "e-ui")
            put("headSeq", 0)
            put("reset", false)
            put("snapshot", kotlinx.serialization.json.JsonNull)
            put("events", buildJsonArray { })
        }
    }

    override fun openEventsSocket(
        connection: NodeConnection,
        afterSeq: Long,
        epoch: String?,
        listener: EventSocketListener,
    ): EventSocketHandle {
        calls += "openEventsSocket:$afterSeq:$epoch"
        return object : EventSocketHandle {
            override fun close() = Unit
        }
    }
}
