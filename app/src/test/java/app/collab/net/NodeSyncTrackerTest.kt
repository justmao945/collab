package app.collab.net

import app.collab.FakeNodeGateway
import app.collab.data.NodeCatalogStore
import app.collab.data.NodeSyncCache
import app.collab.data.TrackedActiveWorkers
import app.collab.data.WorkerActivityTracker
import app.collab.data.WorkerSummaryStore
import app.collab.data.trackedActiveKey
import app.collab.model.NodeAgent
import app.collab.model.PairedNode
import app.collab.model.ProjectInfo
import app.collab.model.RemoteNodeCachePolicy
import app.collab.model.WorkerSummary
import app.collab.testPairedNode
import kotlinx.coroutines.CoroutineScope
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
        initial: List<TrackedActiveWorkers> = emptyList(),
    ) : WorkerActivityTracker {
        val entries = LinkedHashMap<String, TrackedActiveWorkers>().apply {
            initial.forEach { put(trackedActiveKey(it.nodeId, it.deviceId), it) }
        }
        var writes: Int = 0
        val tracked: TrackedActiveWorkers? get() = entries.values.firstOrNull()

        override suspend fun getTrackedActiveWorkers(nodeId: String, deviceId: String): TrackedActiveWorkers? =
            entries[trackedActiveKey(nodeId, deviceId)]

        override suspend fun listTrackedActiveWorkers(): List<TrackedActiveWorkers> = entries.values.toList()

        override suspend fun setTrackedActiveWorkers(value: TrackedActiveWorkers?) {
            if (value == null) entries.clear()
            else entries[trackedActiveKey(value.nodeId, value.deviceId)] = value
            writes++
        }

        override suspend fun clearAllTrackedActiveWorkers() {
            entries.clear()
            writes++
        }

        override suspend fun clearTrackedActiveWorkers(nodeId: String, deviceId: String) {
            entries.remove(trackedActiveKey(nodeId, deviceId))
            writes++
        }
    }

    private class FakeSyncCache(vararg initial: PairedNode) : NodeSyncCache {
        val nodes = initial.toMutableList()
        override val catalog = NodeCatalogStore()
        var replaceCount = 0

        override suspend fun listPaired(): List<PairedNode> = nodes.toList()

        override suspend fun getPaired(nodeId: String): PairedNode? =
            nodes.firstOrNull { it.nodeId == nodeId }

        override suspend fun savePaired(node: PairedNode) {
            nodes.removeAll { it.nodeId == node.nodeId }
            nodes += node
        }

        override suspend fun removePaired(nodeId: String) {
            nodes.removeAll { it.nodeId == nodeId }
        }

        override suspend fun replaceRemoteDataOwnedBy(
            identity: app.collab.model.NodeIdentity,
            projects: List<ProjectInfo>,
            agents: List<NodeAgent>,
        ): Boolean {
            if (!RemoteNodeCachePolicy.ownsCache(getPaired(identity.nodeId), identity.nodeId, identity.deviceId)) {
                return false
            }
            catalog.replace(identity.nodeId, projects, agents)
            replaceCount++
            return true
        }
    }

    private val tracker = FakeActivityTracker()

    private val paired = testPairedNode(
        nodeId = "node-1",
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
        profileId = "small",
        profileName = "Small Worker",
        status = status,
        currentActivity = activity,
        updatedAt = updatedAt,
    )

    private fun controller(
        scope: CoroutineScope,
        cache: NodeSyncCache,
        workers: WorkerSummaryStore,
        gateway: NodeGateway,
        activePollMs: Long = 100L,
        idlePollMs: Long = 1_000L,
        onWorkerTerminal: suspend (String, WorkerSummary) -> Unit = { _, _ -> },
    ) = MultiNodeSyncController(
        scope = scope,
        cache = cache,
        activityTracker = tracker,
        workers = workers,
        gateway = gateway,
        foreground = MutableStateFlow(true),
        onWorkerTerminal = onWorkerTerminal,
        activePollMs = activePollMs,
        idlePollMs = idlePollMs,
    )

    @Test
    fun processRestartOfflineCompletionTriggersFromPersistedActiveId() = runTest {
        val gateway = FakeNodeGateway()
        gateway.workers = listOf(worker("w1", "running"))
        val cache = FakeSyncCache(paired)
        val firstStore = WorkerSummaryStore()
        val firstController = controller(backgroundScope, cache, firstStore, gateway)
        firstController.start(MutableStateFlow(listOf(paired)))
        runCurrent()
        assertEquals(setOf("w1"), tracker.tracked?.workerIds)
        firstController.stop()

        // Process death: fresh in-memory store/controller; Worker finished while offline.
        gateway.workers = listOf(worker("w1", "idle"))
        val restartedStore = WorkerSummaryStore()
        val terminals = mutableListOf<Pair<String, WorkerSummary>>()
        val restarted = controller(backgroundScope, cache, restartedStore, gateway) { nodeId, worker ->
            terminals += nodeId to worker
        }
        restarted.start(MutableStateFlow(listOf(paired)))
        runCurrent()

        assertEquals(listOf("w1"), terminals.map { it.second.id })
        assertEquals("node-1", terminals.single().first)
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
        val terminals = mutableListOf<Pair<String, WorkerSummary>>()
        val controller = controller(backgroundScope, cache, WorkerSummaryStore(), gateway) { nodeId, worker ->
            terminals += nodeId to worker
        }
        controller.start(MutableStateFlow(listOf(paired)))
        runCurrent()

        assertTrue(terminals.isEmpty())
        assertEquals(paired.nodeId, tracker.tracked?.nodeId)
        assertEquals(paired.deviceId, tracker.tracked?.deviceId)
        assertEquals(setOf<String>(), tracker.tracked?.workerIds)
        controller.stop()
    }

    @Test
    fun repeatPollDedupesTerminalCompletionAndTracksNewActiveSet() = runTest {
        tracker.setTrackedActiveWorkers(TrackedActiveWorkers(paired.nodeId, paired.deviceId, setOf("w1")))
        val gateway = FakeNodeGateway()
        gateway.workers = listOf(worker("w1", "idle"), worker("w2", "running"))
        val cache = FakeSyncCache(paired)
        val terminals = mutableListOf<Pair<String, WorkerSummary>>()
        val controller = controller(backgroundScope, cache, WorkerSummaryStore(), gateway) { nodeId, worker ->
            terminals += nodeId to worker
        }
        controller.start(MutableStateFlow(listOf(paired)))
        runCurrent()
        assertEquals(listOf("w1"), terminals.map { it.second.id })
        assertEquals(setOf("w2"), tracker.tracked?.workerIds)

        advanceTimeBy(100L)
        runCurrent()
        assertEquals(listOf("w1"), terminals.map { it.second.id })
        assertEquals(setOf("w2"), tracker.tracked?.workerIds)

        gateway.workers = listOf(worker("w1", "idle"), worker("w2", "idle"))
        advanceTimeBy(100L)
        runCurrent()
        assertEquals(listOf("w1", "w2"), terminals.map { it.second.id })
        assertEquals(setOf<String>(), tracker.tracked?.workerIds)

        advanceTimeBy(1_000L)
        runCurrent()
        assertEquals(2, terminals.size)
        controller.stop()
    }

    @Test
    fun identityChangeIgnoresPreviousOwnersTrackedIds() = runTest {
        tracker.setTrackedActiveWorkers(
            TrackedActiveWorkers(
                nodeId = "node-old",
                deviceId = "device-old",
                workerIds = setOf("w1", "w-other"),
            ),
        )
        val gateway = FakeNodeGateway()
        gateway.workers = listOf(worker("w1", "idle"), worker("w2", "running"))
        val cache = FakeSyncCache(paired)
        val terminals = mutableListOf<Pair<String, WorkerSummary>>()
        val controller = controller(backgroundScope, cache, WorkerSummaryStore(), gateway) { nodeId, worker ->
            terminals += nodeId to worker
        }
        controller.start(MutableStateFlow(listOf(paired)))
        runCurrent()

        assertTrue("old owner's tracked terminal ids must not wake the new pairing", terminals.isEmpty())
        val entry = tracker.entries[trackedActiveKey(paired.nodeId, paired.deviceId)]
        assertEquals(paired.nodeId, entry?.nodeId)
        assertEquals(paired.deviceId, entry?.deviceId)
        assertEquals(setOf("w2"), entry?.workerIds)
        controller.stop()
    }

    @Test
    fun localUnpairClearsTrackingSoRepairedBaselineHistoryDoesNotTrigger() = runTest {
        val gateway = FakeNodeGateway()
        gateway.workers = listOf(worker("w1", "running"))
        val cache = FakeSyncCache(paired)
        val controller = controller(backgroundScope, cache, WorkerSummaryStore(), gateway)
        controller.start(MutableStateFlow(listOf(paired)))
        runCurrent()
        assertEquals(setOf("w1"), tracker.tracked?.workerIds)
        controller.stop()

        // Local unpair clears pairing/tracker; re-pair later is a fresh baseline.
        cache.nodes.clear()
        tracker.setTrackedActiveWorkers(null)

        cache.nodes += paired.copy(deviceId = "device-new", token = "token-new")
        gateway.workers = listOf(worker("w1", "idle"))
        val terminals = mutableListOf<Pair<String, WorkerSummary>>()
        val repaired = controller(backgroundScope, cache, WorkerSummaryStore(), gateway) { nodeId, worker ->
            terminals += nodeId to worker
        }
        repaired.start(MutableStateFlow(listOf(cache.nodes.single())))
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
        val terminals = mutableListOf<Pair<String, WorkerSummary>>()
        val controller = controller(backgroundScope, cache, WorkerSummaryStore(), gateway) { nodeId, worker ->
            terminals += nodeId to worker
        }
        controller.start(MutableStateFlow(listOf(paired)))
        runCurrent()
        assertEquals(setOf("w1"), tracker.tracked?.workerIds)

        controller.watchWorker("w1")
        gateway.workers = listOf(worker("w1", "idle"))
        assertTrue(controller.refreshWorker("w1").isSuccess)
        assertEquals(listOf("w1"), terminals.map { it.second.id })
        assertEquals(setOf<String>(), tracker.tracked?.workerIds)

        // The subsequent full reconciliation must not fire the same completion again.
        assertTrue(controller.refreshNow().isSuccess)
        assertEquals(1, terminals.size)
        controller.stop()
    }

    @Test
    fun failedTerminalWakeKeepsTrackedIdAndRetriesWithoutDuplicating() = runTest {
        tracker.setTrackedActiveWorkers(TrackedActiveWorkers(paired.nodeId, paired.deviceId, setOf("w1")))
        val gateway = FakeNodeGateway()
        gateway.workers = listOf(worker("w1", "idle"))
        val cache = FakeSyncCache(paired)
        var attempts = 0
        val terminals = mutableListOf<String>()
        val controller = controller(backgroundScope, cache, WorkerSummaryStore(), gateway) { _, worker ->
            attempts++
            if (attempts == 1) throw IllegalStateException("wake failed")
            terminals += worker.id
        }
        controller.start(MutableStateFlow(listOf(paired)))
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
