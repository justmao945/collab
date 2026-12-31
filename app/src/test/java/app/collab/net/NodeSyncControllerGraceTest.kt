package app.collab.net

import app.collab.FakeNodeGateway
import app.collab.data.NodeCatalogStore
import app.collab.data.NodeSyncCache
import app.collab.data.TrackedActiveWorkers
import app.collab.data.WorkerActivityTracker
import app.collab.data.WorkerSummaryStore
import app.collab.data.trackedActiveKey
import app.collab.model.NodeAgent
import app.collab.model.NodeIdentity
import app.collab.model.PairedNode
import app.collab.model.ProjectInfo
import app.collab.model.RemoteNodeCachePolicy
import app.collab.model.WorkerSummary
import app.collab.testPairedNode
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** Grace-window behavior after the app leaves the foreground with active workers. */
@OptIn(ExperimentalCoroutinesApi::class)
class NodeSyncControllerGraceTest {
    private class FakeCache(vararg initial: PairedNode) : NodeSyncCache {
        val nodes = initial.toMutableList()
        override val catalog = NodeCatalogStore()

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
            identity: NodeIdentity,
            projects: List<ProjectInfo>,
            agents: List<NodeAgent>,
        ): Boolean {
            if (!RemoteNodeCachePolicy.ownsCache(getPaired(identity.nodeId), identity.nodeId, identity.deviceId)) {
                return false
            }
            catalog.replace(identity.nodeId, projects, agents)
            return true
        }
    }

    private class FakeTracker : WorkerActivityTracker {
        val entries = LinkedHashMap<String, TrackedActiveWorkers>()

        override suspend fun getTrackedActiveWorkers(nodeId: String, deviceId: String): TrackedActiveWorkers? =
            entries[trackedActiveKey(nodeId, deviceId)]

        override suspend fun listTrackedActiveWorkers(): List<TrackedActiveWorkers> = entries.values.toList()

        override suspend fun setTrackedActiveWorkers(value: TrackedActiveWorkers?) {
            if (value != null) entries[trackedActiveKey(value.nodeId, value.deviceId)] = value
        }

        override suspend fun clearAllTrackedActiveWorkers() = entries.clear()

        override suspend fun clearTrackedActiveWorkers(nodeId: String, deviceId: String) {
            entries.remove(trackedActiveKey(nodeId, deviceId))
        }
    }

    private val paired = testPairedNode(
        nodeId = "node-1",
        nodeName = "Node One",
        deviceId = "device-1",
        token = "token-1",
        pairedAt = 100,
    )

    private fun worker(id: String, status: String) = WorkerSummary(
        id = id,
        name = "Worker $id",
        projectId = "p1",
        projectName = "Fixture",
        profileId = "small",
        profileName = "Small Worker",
        status = status,
        createdAt = 1000,
        updatedAt = 1000,
    )

    private fun controller(
        scope: kotlinx.coroutines.CoroutineScope,
        gateway: FakeNodeGateway,
        foreground: MutableStateFlow<Boolean>,
        graceMs: Long,
    ) = MultiNodeSyncController(
        scope = scope,
        cache = FakeCache(paired),
        activityTracker = FakeTracker(),
        workers = WorkerSummaryStore(),
        gateway = gateway,
        foreground = foreground,
        onWorkerTerminal = { _, _ -> },
        clock = { 5_000L },
        activePollMs = 100L,
        idlePollMs = 1_000L,
        backgroundGraceMs = graceMs,
    )

    @Test
    fun backgroundKeepsPollingActiveWorkersForGraceWindowThenStops() = runTest {
        val gateway = FakeNodeGateway().apply { workers = listOf(worker("w1", "running")) }
        val foreground = MutableStateFlow(true)
        val controller = controller(
            backgroundScope,
            gateway,
            foreground,
            MultiNodeSyncController.BACKGROUND_GRACE_MS,
        )
        controller.start(MutableStateFlow(listOf(paired)))
        runCurrent()
        val callsBeforeBackground = gateway.calls.size

        foreground.value = false
        runCurrent()
        advanceTimeBy(10_000L)
        runCurrent()
        assertTrue(
            "polls continue during the 3 minute grace window",
            gateway.calls.size > callsBeforeBackground,
        )

        // Past the grace window the loop stops without needing another foreground change.
        advanceTimeBy(MultiNodeSyncController.BACKGROUND_GRACE_MS)
        runCurrent()
        val callsAfterGrace = gateway.calls.size
        advanceTimeBy(30_000L)
        runCurrent()
        assertEquals(callsAfterGrace, gateway.calls.size)
        controller.stop()
    }

    @Test
    fun backgroundStopsImmediatelyWhenNothingIsActive() = runTest {
        val gateway = FakeNodeGateway().apply { workers = listOf(worker("w1", "idle")) }
        val foreground = MutableStateFlow(true)
        val controller = controller(
            backgroundScope,
            gateway,
            foreground,
            MultiNodeSyncController.BACKGROUND_GRACE_MS,
        )
        controller.start(MutableStateFlow(listOf(paired)))
        runCurrent()
        val callsBeforeBackground = gateway.calls.size
        foreground.value = false
        runCurrent()
        advanceTimeBy(30_000L)
        runCurrent()
        assertEquals(callsBeforeBackground, gateway.calls.size)
        controller.stop()
    }
}
