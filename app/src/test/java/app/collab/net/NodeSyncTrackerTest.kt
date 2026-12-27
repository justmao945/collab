package app.collab.net

import app.collab.FakeNodeGateway
import app.collab.data.NodeSyncCache
import app.collab.data.TrackedActiveWorkers
import app.collab.data.WorkerActivityTracker
import app.collab.data.WorkerSummaryStore
import app.collab.model.NodeAgent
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
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class NodeSyncTrackerTest {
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
    fun processRestartOfflineCompletionTriggersFromPersistedActiveId() = runTest {
        val gateway = FakeNodeGateway()
        gateway.workers = listOf(worker("w1", "running"))
        val cache = FakeSyncCache(paired)
        val firstStore = WorkerSummaryStore()
        val firstController = NodeSyncController(
            scope = backgroundScope,
            cache = cache,
            activityTracker = tracker,
            workers = firstStore,
            gateway = gateway,
            foreground = MutableStateFlow(true),
            onWorkerTerminal = {},
            activePollMs = 100L,
            idlePollMs = 1_000L,
        )
        firstController.start(MutableStateFlow<PairedNode?>(paired))
        runCurrent()
        assertEquals(setOf("w1"), tracker.tracked?.workerIds)
        firstController.stop()

        // Process death: fresh in-memory store/controller; Worker finished while offline.
        gateway.workers = listOf(worker("w1", "idle"))
        val restartedStore = WorkerSummaryStore()
        val terminals = mutableListOf<WorkerSummary>()
        val restarted = NodeSyncController(
            scope = backgroundScope,
            cache = cache,
            activityTracker = tracker,
            workers = restartedStore,
            gateway = gateway,
            foreground = MutableStateFlow(true),
            onWorkerTerminal = { terminals += it },
            activePollMs = 100L,
            idlePollMs = 1_000L,
        )
        restarted.start(MutableStateFlow<PairedNode?>(paired))
        runCurrent()

        assertEquals(listOf("w1"), terminals.map { it.id })
        assertEquals(setOf<String>(), tracker.tracked?.workerIds)
        assertEquals(paired.nodeId, tracker.tracked?.nodeId)
        assertEquals(paired.deviceId, tracker.tracked?.deviceId)

        // Terminal workers remain history and never trigger again on later polls.
        advanceTimeBy(1_000L)
        runCurrent()
        assertEquals(1, terminals.size)
        restarted.stop()
    }

    @Test
    fun firstEverBaselineTerminalHistoryNeverTriggers() = runTest {
        val gateway = FakeNodeGateway()
        gateway.workers = listOf(
            worker("w-idle", "idle"),
            worker("w-failed", "failed"),
            worker("w-cancelled", "cancelled"),
            worker("w-interrupted", "interrupted"),
        )
        val cache = FakeSyncCache(paired)
        val terminals = mutableListOf<WorkerSummary>()
        val controller = NodeSyncController(
            scope = backgroundScope,
            cache = cache,
            activityTracker = tracker,
            workers = WorkerSummaryStore(),
            gateway = gateway,
            foreground = MutableStateFlow(true),
            onWorkerTerminal = { terminals += it },
            activePollMs = 100L,
            idlePollMs = 1_000L,
        )
        controller.start(MutableStateFlow<PairedNode?>(paired))
        runCurrent()

        assertTrue(terminals.isEmpty())
        assertEquals(paired.nodeId, tracker.tracked?.nodeId)
        assertEquals(paired.deviceId, tracker.tracked?.deviceId)
        assertEquals(setOf<String>(), tracker.tracked?.workerIds)
        controller.stop()
    }

    @Test
    fun repeatPollDedupesTerminalCompletionAndTracksNewActiveSet() = runTest {
        tracker.tracked = TrackedActiveWorkers(paired.nodeId, paired.deviceId, setOf("w1"))
        val gateway = FakeNodeGateway()
        gateway.workers = listOf(worker("w1", "idle"), worker("w2", "running"))
        val cache = FakeSyncCache(paired)
        val terminals = mutableListOf<WorkerSummary>()
        val controller = NodeSyncController(
            scope = backgroundScope,
            cache = cache,
            activityTracker = tracker,
            workers = WorkerSummaryStore(),
            gateway = gateway,
            foreground = MutableStateFlow(true),
            onWorkerTerminal = { terminals += it },
            activePollMs = 100L,
            idlePollMs = 1_000L,
        )
        controller.start(MutableStateFlow<PairedNode?>(paired))
        runCurrent()
        assertEquals(listOf("w1"), terminals.map { it.id })
        assertEquals(setOf("w2"), tracker.tracked?.workerIds)

        advanceTimeBy(100L)
        runCurrent()
        assertEquals(listOf("w1"), terminals.map { it.id })
        assertEquals(setOf("w2"), tracker.tracked?.workerIds)

        gateway.workers = listOf(worker("w1", "idle"), worker("w2", "idle"))
        advanceTimeBy(100L)
        runCurrent()
        assertEquals(listOf("w1", "w2"), terminals.map { it.id })
        assertEquals(setOf<String>(), tracker.tracked?.workerIds)

        advanceTimeBy(1_000L)
        runCurrent()
        assertEquals(2, terminals.size)
        controller.stop()
    }

    @Test
    fun identityChangeIgnoresPreviousOwnersTrackedIds() = runTest {
        tracker.tracked = TrackedActiveWorkers(
            nodeId = "node-old",
            deviceId = "device-old",
            workerIds = setOf("w1", "w-other"),
        )
        val gateway = FakeNodeGateway()
        gateway.workers = listOf(worker("w1", "idle"), worker("w2", "running"))
        val cache = FakeSyncCache(paired)
        val terminals = mutableListOf<WorkerSummary>()
        val controller = NodeSyncController(
            scope = backgroundScope,
            cache = cache,
            activityTracker = tracker,
            workers = WorkerSummaryStore(),
            gateway = gateway,
            foreground = MutableStateFlow(true),
            onWorkerTerminal = { terminals += it },
            activePollMs = 100L,
            idlePollMs = 1_000L,
        )
        controller.start(MutableStateFlow<PairedNode?>(paired))
        runCurrent()

        assertTrue("old owner's tracked terminal ids must not wake the new pairing", terminals.isEmpty())
        assertEquals(paired.nodeId, tracker.tracked?.nodeId)
        assertEquals(paired.deviceId, tracker.tracked?.deviceId)
        assertEquals(setOf("w2"), tracker.tracked?.workerIds)
        controller.stop()
    }

    @Test
    fun localUnpairClearsTrackingSoRepairedBaselineHistoryDoesNotTrigger() = runTest {
        val gateway = FakeNodeGateway()
        gateway.workers = listOf(worker("w1", "running"))
        val cache = FakeSyncCache(paired)
        val controller = NodeSyncController(
            scope = backgroundScope,
            cache = cache,
            activityTracker = tracker,
            workers = WorkerSummaryStore(),
            gateway = gateway,
            foreground = MutableStateFlow(true),
            onWorkerTerminal = {},
            activePollMs = 100L,
            idlePollMs = 1_000L,
        )
        controller.start(MutableStateFlow<PairedNode?>(paired))
        runCurrent()
        assertEquals(setOf("w1"), tracker.tracked?.workerIds)
        controller.stop()

        // Local unpair clears pairing/tracker (NodeCacheStore.clearPaired deletes the setting).
        cache.paired = null
        tracker.setTrackedActiveWorkers(null)

        // Re-pair later; terminal history is now a first-ever baseline, not a completion wake.
        cache.paired = paired.copy(deviceId = "device-new", token = "token-new")
        gateway.workers = listOf(worker("w1", "idle"))
        val terminals = mutableListOf<WorkerSummary>()
        val repaired = NodeSyncController(
            scope = backgroundScope,
            cache = cache,
            activityTracker = tracker,
            workers = WorkerSummaryStore(),
            gateway = gateway,
            foreground = MutableStateFlow(true),
            onWorkerTerminal = { terminals += it },
            activePollMs = 100L,
            idlePollMs = 1_000L,
        )
        repaired.start(MutableStateFlow<PairedNode?>(cache.paired))
        runCurrent()
        assertTrue(terminals.isEmpty())
        assertEquals(setOf<String>(), tracker.tracked?.workerIds)
        repaired.stop()
    }

    @Test
    fun detailRefreshTracksActiveAndTriggersTerminalOnce() = runTest {
        val gateway = FakeNodeGateway()
        gateway.workers = listOf(worker("w1", "running"))
        val cache = FakeSyncCache(paired)
        val terminals = mutableListOf<WorkerSummary>()
        val controller = NodeSyncController(
            scope = backgroundScope,
            cache = cache,
            activityTracker = tracker,
            workers = WorkerSummaryStore(),
            gateway = gateway,
            foreground = MutableStateFlow(true),
            onWorkerTerminal = { terminals += it },
            activePollMs = 100L,
            idlePollMs = 1_000L,
        )
        controller.start(MutableStateFlow<PairedNode?>(paired))
        runCurrent()
        assertEquals(setOf("w1"), tracker.tracked?.workerIds)

        controller.watchWorker("w1")
        gateway.workers = listOf(worker("w1", "idle"))
        assertTrue(controller.refreshWorker("w1").isSuccess)
        assertEquals(listOf("w1"), terminals.map { it.id })
        assertEquals(setOf<String>(), tracker.tracked?.workerIds)

        // The subsequent full reconciliation must not fire the same completion again.
        assertTrue(controller.refreshNow().isSuccess)
        assertEquals(1, terminals.size)
        controller.stop()
    }

    @Test
    fun failedTerminalWakeKeepsTrackedIdAndRetriesWithoutDuplicating() = runTest {
        tracker.tracked = TrackedActiveWorkers(paired.nodeId, paired.deviceId, setOf("w1"))
        val gateway = FakeNodeGateway()
        gateway.workers = listOf(worker("w1", "idle"))
        val cache = FakeSyncCache(paired)
        var attempts = 0
        val terminals = mutableListOf<String>()
        val controller = NodeSyncController(
            scope = backgroundScope,
            cache = cache,
            activityTracker = tracker,
            workers = WorkerSummaryStore(),
            gateway = gateway,
            foreground = MutableStateFlow(true),
            onWorkerTerminal = {
                attempts++
                if (attempts == 1) throw IllegalStateException("wake failed")
                terminals += it.id
            },
            activePollMs = 100L,
            idlePollMs = 1_000L,
        )
        controller.start(MutableStateFlow<PairedNode?>(paired))
        runCurrent()

        assertEquals(1, attempts)
        assertEquals(setOf("w1"), tracker.tracked?.workerIds)

        advanceTimeBy(1_000L)
        runCurrent()
        assertEquals(2, attempts)
        assertEquals(listOf("w1"), terminals)
        assertEquals(setOf<String>(), tracker.tracked?.workerIds)

        advanceTimeBy(1_000L)
        runCurrent()
        assertEquals(2, attempts)
        controller.stop()
    }
}
