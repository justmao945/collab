package app.collab.net

import app.collab.FakeNodeGateway
import app.collab.data.NodeCatalogStore
import app.collab.data.NodeSyncCache
import app.collab.data.TrackedActiveWorkers
import app.collab.data.WorkerActivityTracker
import app.collab.data.WorkerSummaryStore
import app.collab.data.trackedActiveKey
import app.collab.model.NodeAgent
import app.collab.model.NodeInfo
import app.collab.model.PairedNode
import app.collab.model.ProjectInfo
import app.collab.model.RemoteNodeCachePolicy
import app.collab.model.WorkerSummary
import app.collab.testLanEndpoint
import app.collab.testPairedNode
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
    private class FakeSyncCache(vararg initial: PairedNode) : NodeSyncCache {
        val nodes = initial.toMutableList()
        override val catalog = NodeCatalogStore()
        var replaceCount = 0
        val projects: List<ProjectInfo> get() = catalog.projectsByNode.value.values.flatten()
        val agents: List<NodeAgent> get() = catalog.agentsByNode.value.values.flatten()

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

    private class FakeActivityTracker(
        initial: TrackedActiveWorkers? = null,
    ) : WorkerActivityTracker {
        val entries = LinkedHashMap<String, TrackedActiveWorkers>().apply {
            if (initial != null) put(trackedActiveKey(initial.nodeId, initial.deviceId), initial)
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

    private fun MultiNodeSyncController.status(nodeId: String = "node-1"): SyncStatus =
        statuses.value[nodeId] ?: SyncStatus()

    private fun MultiNodeSyncController.info(nodeId: String = "node-1"): NodeInfo? =
        nodeInfos.value[nodeId]

    private fun controller(
        scope: kotlinx.coroutines.CoroutineScope,
        cache: NodeSyncCache,
        workers: WorkerSummaryStore,
        gateway: NodeGateway,
        foreground: MutableStateFlow<Boolean> = MutableStateFlow(true),
        terminals: MutableList<Pair<String, WorkerSummary>>? = null,
        clock: () -> Long = { 5_000L },
        activePollMs: Long = 100L,
        idlePollMs: Long = 1_000L,
        backgroundGraceMs: Long = 0L,
    ) = MultiNodeSyncController(
        scope = scope,
        cache = cache,
        activityTracker = tracker,
        workers = workers,
        gateway = gateway,
        foreground = foreground,
        onWorkerTerminal = { nodeId, worker -> terminals?.add(nodeId to worker) },
        clock = clock,
        activePollMs = activePollMs,
        idlePollMs = idlePollMs,
        backgroundGraceMs = backgroundGraceMs,
    )

    @Test
    fun foregroundPollFetchesProjectsAgentsAndAllWorkerPagesInOrder() = runTest {
        val gateway = FakeNodeGateway()
        gateway.projects = listOf(ProjectInfo("p1", "Fixture", "/work", 1))
        gateway.agents = listOf(
            NodeAgent(
                id = "small",
                name = "Small Worker",
                description = "Builds",
                provider = "opencode-go",
                modelAlias = "deepseek-v4.1-flash",
                modelName = "DeepSeek V4.1 Flash",
                modelId = "deepseek-v4.1-flash",
                effort = "low",
                revision = 2,
                tier = "small",
                executor = "builtin",
                role = "",
                configured = true,
            ),
        )
        gateway.workerPages = listOf(
            WorkerPage(listOf(worker("w2", "idle")), "next"),
            WorkerPage(listOf(worker("w1", "running", "working")), ""),
        )
        val cache = FakeSyncCache(paired)
        val store = WorkerSummaryStore()
        val terminals = mutableListOf<Pair<String, WorkerSummary>>()
        var now = 5_000L
        val controller = controller(backgroundScope, cache, store, gateway, terminals = terminals, clock = { now })
        controller.start(MutableStateFlow(listOf(paired)))
        runCurrent()

        assertEquals(listOf("w2", "w1"), store.snapshot().map { it.id })
        assertEquals(1, cache.replaceCount)
        assertEquals("Fixture", cache.projects.single().name)
        assertEquals("small", cache.agents.single().id)
        assertEquals("node-1", controller.info()?.nodeId)
        assertTrue(controller.status().connected)
        assertNull(controller.status().lastError)
        assertEquals(5_000L, controller.status().lastSyncedAt)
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
        assertEquals(listOf("w1"), terminals.map { it.second.id })
        assertEquals("idle", terminals.single().second.status)
        assertEquals("node-1", terminals.single().first)
        assertEquals(6_000L, controller.status().lastSyncedAt)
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
        val controller = controller(backgroundScope, cache, store, gateway)
        controller.start(MutableStateFlow(listOf(paired)))
        runCurrent()

        assertTrue(store.snapshot().isEmpty())
        assertEquals(0, cache.replaceCount)
        assertNull(controller.info())
        assertFalse(controller.status().connected)
        assertTrue(controller.status().lastError!!.contains("identity", ignoreCase = true))
        assertEquals(listOf("getNode:node-1:${testLanEndpoint().url}"), gateway.calls)
        controller.stop()
    }

    @Test
    fun partialTransportFailureKeepsPreviousSummariesAndCaches() = runTest {
        val gateway = FakeNodeGateway()
        gateway.workers = listOf(worker("w1", "running", "initial"))
        val cache = FakeSyncCache(paired)
        val store = WorkerSummaryStore()
        val controller = controller(backgroundScope, cache, store, gateway)
        controller.start(MutableStateFlow(listOf(paired)))
        runCurrent()
        assertEquals(1, cache.replaceCount)
        assertEquals("initial", store.snapshot().single().currentActivity)

        gateway.getNodeHandler = { throw NodeTransportException("offline") }
        advanceTimeBy(100L)
        runCurrent()
        assertEquals(1, cache.replaceCount)
        assertEquals("initial", store.snapshot().single().currentActivity)
        assertEquals("offline", controller.status().lastError)
        assertFalse(controller.status().connected)
        assertFalse(controller.status().syncing)
        controller.stop()
    }

    @Test
    fun backgroundStopsRequestsAndResumeRefreshesImmediately() = runTest {
        val gateway = FakeNodeGateway()
        gateway.workers = listOf(worker("w1", "running"))
        val cache = FakeSyncCache(paired)
        val store = WorkerSummaryStore()
        val foreground = MutableStateFlow(true)
        val controller = controller(backgroundScope, cache, store, gateway, foreground)
        val pairedFlow = MutableStateFlow(listOf(paired))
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
            cache.nodes[0] = paired.copy(deviceId = "device-other", token = "token-other")
            gateway.nodeInfo
        }
        val controller = controller(backgroundScope, cache, store, gateway, foreground = MutableStateFlow(false))
        controller.start(MutableStateFlow(listOf(paired)))
        runCurrent()
        val result = controller.refreshNow()
        assertTrue(result.isSuccess)
        assertTrue(store.snapshot().isEmpty())
        assertEquals(0, cache.replaceCount)
        assertNull(controller.info())
        assertFalse(controller.status().connected)
        controller.stop()
    }

    @Test
    fun screenEntryRefreshFetchesWatchedWorkerDetailSummary() = runTest {
        val gateway = FakeNodeGateway()
        gateway.workers = listOf(worker("w1", "running", "list-activity"))
        val cache = FakeSyncCache(paired)
        val store = WorkerSummaryStore()
        val controller = controller(backgroundScope, cache, store, gateway, foreground = MutableStateFlow(false))
        controller.start(MutableStateFlow(listOf(paired)))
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
        val cache = FakeSyncCache()
        val store = WorkerSummaryStore()
        val controller = controller(backgroundScope, cache, store, FakeNodeGateway())
        assertTrue(controller.refreshNow().isFailure)
        cache.nodes += paired
        controller.start(MutableStateFlow(listOf(paired)))
        runCurrent()
        assertTrue(controller.status().connected)
        controller.stop()
        assertNull(controller.info())
        assertFalse(controller.status().connected)
        assertTrue(controller.statuses.value.isEmpty())
        assertTrue(controller.nodeInfos.value.isEmpty())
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
                store.mergeMutation("node-1", worker("w-new", "running", updatedAt = 2000))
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
        val controller = controller(backgroundScope, cache, store, gateway, foreground = MutableStateFlow(false))

        assertTrue(controller.refreshNow().isSuccess)
        assertEquals(listOf("w-new"), store.snapshot().map { it.id })
        assertNull("stale poll must not overwrite newer active tracking", tracker.tracked)
        assertTrue(controller.status().connected)
        assertNull(controller.status().lastError)

        assertTrue(controller.refreshNow().isSuccess)
        assertEquals(listOf("w-old", "w-new"), store.snapshot().map { it.id })
        assertEquals(setOf("w-new"), tracker.tracked?.workerIds)
    }

    @Test
    fun perNodePollsStayIndependentAndUnpairingDropsOnlyThatNode() = runTest {
        val node1 = testPairedNode(nodeId = "node-1", deviceId = "device-1")
        val node2 = testPairedNode(
            nodeId = "node-2",
            deviceId = "device-1",
            endpoints = listOf(testLanEndpoint("192.168.1.21")),
        )
        val gateway = FakeNodeGateway()
        gateway.nodeInfos = mutableMapOf(
            "node-1" to NodeInfo("node-1", "One", "1", "x"),
            "node-2" to NodeInfo("node-2", "Two", "1", "x"),
        )
        gateway.nodeProjects = mutableMapOf(
            "node-1" to listOf(ProjectInfo("p1", "One")),
            "node-2" to listOf(ProjectInfo("p2", "Two")),
        )
        gateway.nodeAgents = mutableMapOf(
            "node-1" to listOf(NodeAgent(id = "a1", name = "A1")),
            "node-2" to listOf(NodeAgent(id = "a2", name = "A2")),
        )
        gateway.nodeWorkers = mutableMapOf(
            "node-1" to listOf(worker("w1", "running")),
            "node-2" to listOf(worker("w2", "idle")),
        )
        val cache = FakeSyncCache(node1, node2)
        val store = WorkerSummaryStore()
        val terminals = mutableListOf<Pair<String, WorkerSummary>>()
        val pairedFlow = MutableStateFlow(listOf(node1, node2))
        val controller = controller(
            backgroundScope,
            cache,
            store,
            gateway,
            terminals = terminals,
            idlePollMs = 5_000L,
        )
        controller.start(pairedFlow)
        runCurrent()

        assertEquals(listOf("w1"), store.snapshot("node-1").map { it.id })
        assertEquals(listOf("w2"), store.snapshot("node-2").map { it.id })
        assertEquals("node-1", store.nodeIdFor("w1"))
        assertEquals("node-2", store.nodeIdFor("w2"))
        assertEquals("p1", cache.catalog.projects("node-1").single().id)
        assertEquals("p2", cache.catalog.projects("node-2").single().id)
        assertEquals("a1", cache.catalog.agents("node-1").single().id)
        assertEquals("a2", cache.catalog.agents("node-2").single().id)
        assertTrue(controller.status("node-1").connected)
        assertTrue(controller.status("node-2").connected)
        assertEquals("One", controller.info("node-1")?.nodeName)
        assertEquals("Two", controller.info("node-2")?.nodeName)
        assertEquals(setOf("w1"), tracker.entries[trackedActiveKey("node-1", "device-1")]?.workerIds)
        assertEquals(emptySet<String>(), tracker.entries[trackedActiveKey("node-2", "device-1")]?.workerIds)

        // Unpair node-2: its loop stops and its workers/catalog/status disappear; node-1 stays.
        cache.nodes.removeAll { it.nodeId == "node-2" }
        pairedFlow.value = listOf(node1)
        runCurrent()

        assertTrue(store.snapshot("node-2").isEmpty())
        assertEquals(listOf("w1"), store.snapshot("node-1").map { it.id })
        assertTrue(cache.catalog.projects("node-2").isEmpty())
        assertTrue(cache.catalog.agents("node-2").isEmpty())
        assertEquals("p1", cache.catalog.projects("node-1").single().id)
        assertNull(controller.statuses.value["node-2"])
        assertNull(controller.nodeInfos.value["node-2"])
        assertTrue(controller.status("node-1").connected)
        assertNull(tracker.entries[trackedActiveKey("node-2", "device-1")])
        assertEquals(setOf("w1"), tracker.entries[trackedActiveKey("node-1", "device-1")]?.workerIds)
        controller.stop()
    }
}
