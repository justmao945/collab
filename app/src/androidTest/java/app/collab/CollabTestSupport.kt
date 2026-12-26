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
import app.collab.model.KimiCompletion
import app.collab.model.KimiDelta
import app.collab.model.ModelInfo
import app.collab.model.PairedServer
import app.collab.model.ProfileWriteRequest
import app.collab.model.ProjectInfo
import app.collab.model.ToolSpec
import app.collab.model.WorkerCreateRequest
import app.collab.model.WorkerSnapshot
import app.collab.net.EventSocketHandle
import app.collab.net.EventSocketListener
import app.collab.net.KimiGateway
import app.collab.net.QrPayload
import app.collab.net.ServerConnection
import app.collab.net.ServerException
import app.collab.net.ServerGateway
import app.collab.net.ServerTransportException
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

    fun pairedServer(): PairedServer = PairedServer(
        origin = TEST_ORIGIN,
        serverName = "Test Server",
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
    private val scripted: MutableList<KimiCompletion> = Collections.synchronizedList(mutableListOf()),
) : KimiGateway {
    fun enqueue(completion: KimiCompletion) {
        scripted += completion
    }

    override suspend fun streamChat(
        apiKey: String,
        messages: JsonArray,
        tools: List<ToolSpec>,
        reasoningEffort: String,
        onDelta: (KimiDelta) -> Unit,
    ): KimiCompletion {
        val next = synchronized(scripted) {
            if (scripted.isNotEmpty()) scripted.removeAt(0) else null
        } ?: return KimiCompletion(
            content = "ok",
            reasoning = null,
            toolCalls = emptyList(),
            usage = null,
            finishReason = "stop",
        )
        next.reasoning?.let { onDelta(KimiDelta(reasoning = it)) }
        next.content?.let { onDelta(KimiDelta(content = it)) }
        if (next.toolCalls.isNotEmpty()) onDelta(KimiDelta(toolCallsChanged = true))
        return next
    }

    override suspend fun webSearch(
        apiKey: String,
        query: String,
        count: Int,
        needContent: Boolean,
    ): String = """{"search_results":[]}"""

    override suspend fun fetch(apiKey: String, url: String): String =
        """{"content":""}"""

    override suspend fun testApiKey(apiKey: String) = Unit
}

class FakeUiServerGateway : ServerGateway {
    val calls: MutableList<String> = Collections.synchronizedList(mutableListOf())
    val steerCalls: MutableList<Triple<String, String, String>> = Collections.synchronizedList(mutableListOf())
    val abortCalls: MutableList<Pair<String, String>> = Collections.synchronizedList(mutableListOf())
    val steerAttempts: MutableList<Triple<String, String, String>> = Collections.synchronizedList(mutableListOf())
    val abortAttempts: MutableList<Pair<String, String>> = Collections.synchronizedList(mutableListOf())
    val profileWrites: MutableList<ProfileWriteRequest> = Collections.synchronizedList(mutableListOf())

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

    override suspend fun pair(qr: QrPayload, deviceName: String): ServerConnection {
        calls += "pair"
        return ServerConnection(qr.origin, qr.name ?: "Test", "device-ui", "token-ui")
    }

    override suspend fun getProjects(connection: ServerConnection): List<ProjectInfo> {
        calls += "getProjects"
        return projects
    }

    override suspend fun readProject(
        connection: ServerConnection,
        projectId: String,
        path: String,
        offset: Int,
        limit: Int,
    ): JsonObject = JsonObject(emptyMap())

    override suspend fun getCatalog(connection: ServerConnection): List<ModelInfo> {
        calls += "getCatalog"
        return models
    }

    override suspend fun getProfiles(connection: ServerConnection): List<ChildProfile> {
        calls += "getProfiles"
        return profiles
    }

    override suspend fun createProfile(
        connection: ServerConnection,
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
        connection: ServerConnection,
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
            throw ServerException(409, "revision_conflict", "Profile revision changed")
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
        connection: ServerConnection,
        id: String,
        revision: Int,
    ): ChildProfile {
        calls += "archiveProfile:$id:$revision"
        val existing = profiles.firstOrNull { it.id == id } ?: ChildProfile(id = id)
        val archived = existing.copy(archived = true, revision = revision + 1)
        profiles = profiles.map { if (it.id == id) archived else it }
        return archived
    }

    override suspend fun getWorkers(connection: ServerConnection): List<WorkerSnapshot> {
        calls += "getWorkers"
        return workers
    }

    override suspend fun getWorker(connection: ServerConnection, id: String): WorkerSnapshot {
        calls += "getWorker:$id"
        return workers.firstOrNull { it.id == id } ?: WorkerSnapshot(id = id)
    }

    override suspend fun createWorker(
        connection: ServerConnection,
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
        connection: ServerConnection,
        workerId: String,
        requestId: String,
        message: String,
    ): WorkerSnapshot {
        steerAttempts += Triple(workerId, requestId, message)
        if (steerFailuresRemaining > 0) {
            steerFailuresRemaining--
            throw ServerTransportException("simulated transport failure")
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
        connection: ServerConnection,
        workerId: String,
        requestId: String,
    ): WorkerSnapshot {
        abortAttempts += workerId to requestId
        if (abortFailuresRemaining > 0) {
            abortFailuresRemaining--
            throw ServerTransportException("simulated transport failure")
        }
        calls += "abortWorker:$workerId"
        abortCalls += workerId to requestId
        val existing = workers.firstOrNull { it.id == workerId } ?: WorkerSnapshot(id = workerId)
        val updated = existing.copy(status = "cancelled", updatedAt = existing.updatedAt + 20)
        workers = workers.map { if (it.id == workerId) updated else it }
        return updated
    }

    override suspend fun getEvents(
        connection: ServerConnection,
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
        connection: ServerConnection,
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
