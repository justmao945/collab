package app.collab.net

import app.collab.FakeNodeGateway
import app.collab.data.NodeSyncCache
import app.collab.data.TrackedActiveWorkers
import app.collab.data.WorkerActivityTracker
import app.collab.data.WorkerSummaryStore
import app.collab.model.NodeAgent
import app.collab.model.NodeInfo
import app.collab.model.PairedNode
import app.collab.model.ProjectInfo
import app.collab.model.RemoteNodeCachePolicy
import app.collab.model.WorkerSummary
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class NodeSyncControllerTest {
    private class FakeSyncCache(paired: PairedNode?) : NodeSyncCache {
        var paired: PairedNode? = paired
        var projects: List<ProjectInfo> = emptyList()
        var agents: List<NodeAgent> = emptyList()
        var replaceCount = 0

        override suspend fun getPaired(): PairedNode? = paired

        override suspend fun replaceRemoteDataOwnedBy(
            identity: app.collab.model.NodeIdentity,
            projects: List<ProjectInfo>,
            agents: List<NodeAgent>,
        ): Boolean {
            if (!RemoteNodeCachePolicy.ownsCache(paired, identity.nodeId, identity.deviceId)) return false
            this.projects = projects
            this.agents = agents
            replaceCount++
            return true
        }
    }

    private class FakeActivityTracker(
        initial: TrackedActiveWorkers? = null,
    ) : WorkerActivityTracker {
        var tracked: TrackedActiveWorkers? = initial
        var writes: Int = 0

        override suspend fun getTrackedActiveWorkers(): TrackedActiveWorkers? = tracked

        override suspend fun setTrackedActiveWorkers(value: TrackedActiveWorkers?) {
            tracked = value
            writes++
        }
    }

    private val tracker = FakeActivityTracker()

    private val paired = PairedNode(
        nodeId = "node-1",
        origin = "http://192.168.1.20:7443",
        nodeName = "Node One",
        deviceId = "device-1",
        token = "token-1",
        pairedAt = 100,
    )

    private fun worker(
        id: String,
        status: String,
        activity: String = "",
        updatedAt: Long = 1000,
    ) = WorkerSummary(
        id = id,
        name = "Worker $id",
        projectId = "p1",
        projectName = "Fixture",
        profileId = "task",
        profileName = "Task",
        status = status,
        currentActivity = activity,
        updatedAt = updatedAt,
    )

    @Test
    fun foregroundPollFetchesProjectsAgentsAndAllWorkerPagesInOrder() = runTest {
        val gateway = FakeNodeGateway()
        gateway.projects = listOf(ProjectInfo("p1", "Fixture", "/work", 1))
        gateway.agents = listOf(NodeAgent("task", "Task", "Builds", "kimi", "k", "Kimi", "k3", "high", 2))
        gateway.workerPages = listOf(
            WorkerPage(listOf(worker("w2", "idle")), "next"),
            WorkerPage(listOf(worker("w1", "running", "working")), ""),
        )
        val cache = FakeSyncCache(paired)
        val store = WorkerSummaryStore()
        val terminals = mutableListOf<WorkerSummary>()
        var now = 5_000L
        val controller = NodeSyncController(
            scope = backgroundScope,
            cache = cache,
            activityTracker = tracker,
            workers = store,
            gateway = gateway,
            foreground = MutableStateFlow(true),
            onWorkerTerminal = { terminals += it },
            clock = { now },
            activePollMs = 100L,
            idlePollMs = 1_000L,
        )
        controller.start(MutableStateFlow<PairedNode?>(paired))
        runCurrent()

        assertEquals(listOf("w2", "w1"), store.snapshot().map { it.id })
        assertEquals(1, cache.replaceCount)
        assertEquals("Fixture", cache.projects.single().name)
        assertEquals("task", cache.agents.single().id)
        assertEquals("node-1", controller.nodeInfo.value?.nodeId)
        assertTrue(controller.status.value.connected)
        assertNull(controller.status.value.lastError)
        assertEquals(5_000L, controller.status.value.lastSyncedAt)
        assertTrue("historical terminal baseline must not wake Director", terminals.isEmpty())
        assertTrue(gateway.calls.any { it == "getWorkers:false:null:200" })
        assertTrue(gateway.calls.any { it == "getWorkers:false:1:200" })

        // Active work schedules the 100ms delay; active -> idle transition wakes once.
        gateway.workerPages = listOf(
            WorkerPage(listOf(worker("w2", "idle"), worker("w1", "idle")), ""),
        )
        now = 6_000L
        advanceTimeBy(100L)
        runCurrent()
        assertEquals(listOf("w1"), terminals.map { it.id })
        assertEquals("idle", terminals.single().status)
        assertEquals(6_000L, controller.status.value.lastSyncedAt)
        assertEquals(2, cache.replaceCount)

        // Terminal-only state uses the idle delay; same terminal state does not wake again.
        advanceTimeBy(999L)
        runCurrent()
        assertEquals(2, cache.replaceCount)
        advanceTimeBy(1L)
        runCurrent()
        assertEquals(3, cache.replaceCount)
        assertEquals(1, terminals.size)
        controller.stop()
    }

    @Test
    fun nodeIdMismatchAbortsBeforeAnyCacheOrWorkerWrite() = runTest {
        val gateway = FakeNodeGateway()
        gateway.nodeInfo = NodeInfo(nodeId = "node-other", nodeName = "Wrong", version = "1", startedAt = "x")
        gateway.workers = listOf(worker("w1", "running"))
        val cache = FakeSyncCache(paired)
        val store = WorkerSummaryStore()
        val controller = NodeSyncController(
            scope = backgroundScope,
            cache = cache,
            activityTracker = tracker,
            workers = store,
            gateway = gateway,
            foreground = MutableStateFlow(true),
            onWorkerTerminal = {},
            activePollMs = 100L,
            idlePollMs = 1000L,
        )
        controller.start(MutableStateFlow<PairedNode?>(paired))
        runCurrent()

        assertTrue(store.snapshot().isEmpty())
        assertEquals(0, cache.replaceCount)
        assertNull(controller.nodeInfo.value)
        assertFalse(controller.status.value.connected)
        assertTrue(controller.status.value.lastError!!.contains("identity", ignoreCase = true))
        assertEquals(listOf("getNode:node-1:http://192.168.1.20:7443"), gateway.calls)
        controller.stop()
    }

    @Test
    fun partialTransportFailureKeepsPreviousSummariesAndCaches() = runTest {
        val gateway = FakeNodeGateway()
        gateway.workers = listOf(worker("w1", "running", "initial"))
        val cache = FakeSyncCache(paired)
        val store = WorkerSummaryStore()
        val controller = NodeSyncController(
            scope = backgroundScope,
            cache = cache,
            activityTracker = tracker,
            workers = store,
            gateway = gateway,
            foreground = MutableStateFlow(true),
            onWorkerTerminal = {},
            activePollMs = 100L,
            idlePollMs = 1_000L,
        )
        controller.start(MutableStateFlow<PairedNode?>(paired))
        runCurrent()
        assertEquals(1, cache.replaceCount)
        assertEquals("initial", store.snapshot().single().currentActivity)

        gateway.getNodeHandler = { throw NodeTransportException("offline") }
        advanceTimeBy(100L)
        runCurrent()
        assertEquals(1, cache.replaceCount)
        assertEquals("initial", store.snapshot().single().currentActivity)
        assertEquals("offline", controller.status.value.lastError)
        assertFalse(controller.status.value.connected)
        assertFalse(controller.status.value.syncing)
        controller.stop()
    }

    @Test
    fun backgroundStopsRequestsAndResumeRefreshesImmediately() = runTest {
        val gateway = FakeNodeGateway()
        gateway.workers = listOf(worker("w1", "running"))
        val cache = FakeSyncCache(paired)
        val store = WorkerSummaryStore()
        val foreground = MutableStateFlow(true)
        val controller = NodeSyncController(
            scope = backgroundScope,
            cache = cache,
            activityTracker = tracker,
            workers = store,
            gateway = gateway,
            foreground = foreground,
            onWorkerTerminal = {},
            activePollMs = 100L,
            idlePollMs = 1_000L,
        )
        val pairedFlow = MutableStateFlow<PairedNode?>(paired)
        controller.start(pairedFlow)
        runCurrent()
        val callsAfterInitial = gateway.calls.size
        assertEquals(1, cache.replaceCount)

        foreground.value = false
        runCurrent()
        advanceTimeBy(5_000L)
        runCurrent()
        assertEquals(callsAfterInitial, gateway.calls.size)
        assertEquals(1, cache.replaceCount)

        foreground.value = true
        runCurrent()
        assertEquals(callsAfterInitial + 4, gateway.calls.size)
        assertEquals(2, cache.replaceCount)
        controller.stop()
    }

    @Test
    fun stalePairingDuringFetchDiscardsResponseWithoutPublishing() = runTest {
        val gateway = FakeNodeGateway()
        gateway.workers = listOf(worker("w1", "running"))
        val cache = FakeSyncCache(paired)
        val store = WorkerSummaryStore()
        gateway.getNodeHandler = {
            cache.paired = paired.copy(deviceId = "device-other", token = "token-other")
            gateway.nodeInfo
        }
        val controller = NodeSyncController(
            scope = backgroundScope,
            cache = cache,
            activityTracker = tracker,
            workers = store,
            gateway = gateway,
            foreground = MutableStateFlow(false),
            onWorkerTerminal = {},
            activePollMs = 100L,
            idlePollMs = 1_000L,
        )
        controller.start(MutableStateFlow<PairedNode?>(paired))
        runCurrent()
        val result = controller.refreshNow()
        assertTrue(result.isSuccess)
        assertTrue(store.snapshot().isEmpty())
        assertEquals(0, cache.replaceCount)
        assertNull(controller.nodeInfo.value)
        assertFalse(controller.status.value.connected)
        controller.stop()
    }

    @Test
    fun screenEntryRefreshFetchesWatchedWorkerDetailSummary() = runTest {
        val gateway = FakeNodeGateway()
        gateway.workers = listOf(worker("w1", "running", "list-activity"))
        val cache = FakeSyncCache(paired)
        val store = WorkerSummaryStore()
        val controller = NodeSyncController(
            scope = backgroundScope,
            cache = cache,
            activityTracker = tracker,
            workers = store,
            gateway = gateway,
            foreground = MutableStateFlow(false),
            onWorkerTerminal = {},
            activePollMs = 100L,
            idlePollMs = 1_000L,
        )
        controller.start(MutableStateFlow<PairedNode?>(paired))
        runCurrent()
        controller.watchWorker("w1")
        gateway.workers = listOf(worker("w1", "running", "detail-activity"))
        assertTrue(controller.refreshNow().isSuccess)
        assertEquals("detail-activity", store.snapshot().single().currentActivity)
        assertTrue(gateway.calls.contains("getWorker:w1"))
        controller.watchWorker(null)
        controller.stop()
    }

    @Test
    fun refreshNowFailsWithoutPairingAndDetachedStatusAfterStop() = runTest {
        val cache = FakeSyncCache(null)
        val store = WorkerSummaryStore()
        val controller = NodeSyncController(
            scope = backgroundScope,
            cache = cache,
            activityTracker = tracker,
            workers = store,
            gateway = FakeNodeGateway(),
            foreground = MutableStateFlow(true),
            onWorkerTerminal = {},
            activePollMs = 100L,
            idlePollMs = 1_000L,
        )
        val result = controller.refreshNow()
        assertTrue(result.isFailure)
        cache.paired = paired
        controller.start(MutableStateFlow<PairedNode?>(paired))
        runCurrent()
        assertTrue(controller.status.value.connected)
        controller.stop()
        assertNull(controller.nodeInfo.value)
        assertFalse(controller.status.value.connected)
    }

    @Test
    fun concurrentLocalWorkerMutationPreventsStalePollSnapshotFromPublishing() = runTest {
        val gateway = FakeNodeGateway()
        val cache = FakeSyncCache(paired)
        val store = WorkerSummaryStore()
        var fetches = 0
        gateway.getWorkersHandler = { _, _, _ ->
            fetches++
            if (fetches == 1) {
                // Simulate a Director/UI mutation completing while the poll's list request is
                // in flight, after the poll observed its starting version.
                store.mergeMutation(worker("w-new", "running", updatedAt = 2000))
                WorkerPage(listOf(worker("w-old", "idle", updatedAt = 1000)), "")
            } else {
                WorkerPage(
                    listOf(
                        worker("w-old", "idle", updatedAt = 1000),
                        worker("w-new", "running", updatedAt = 2000),
                    ),
                    "",
                )
            }
        }
        val controller = NodeSyncController(
            scope = backgroundScope,
            cache = cache,
            activityTracker = tracker,
            workers = store,
            gateway = gateway,
            foreground = MutableStateFlow(false),
            onWorkerTerminal = {},
            activePollMs = 100L,
            idlePollMs = 1_000L,
        )

        assertTrue(controller.refreshNow().isSuccess)
        assertEquals(listOf("w-new"), store.snapshot().map { it.id })
        assertNull("stale poll must not overwrite newer active tracking", tracker.tracked)
        assertTrue(controller.status.value.connected)
        assertNull(controller.status.value.lastError)

        assertTrue(controller.refreshNow().isSuccess)
        assertEquals(listOf("w-old", "w-new"), store.snapshot().map { it.id })
        assertEquals(setOf("w-new"), tracker.tracked?.workerIds)
    }
}
