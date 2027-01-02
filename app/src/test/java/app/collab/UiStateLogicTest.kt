package app.collab

import app.collab.data.ChatStore
import app.collab.db.TimelineMessageEntity
import app.collab.director.DirectorPhase
import app.collab.director.DirectorState
import app.collab.model.NodeAgent
import app.collab.model.NodeInfo
import app.collab.model.PairedNode
import app.collab.model.ProjectInfo
import app.collab.model.WorkerSummary
import app.collab.net.SyncStatus
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class UiStateLogicTest {
    @Test
    fun composerSendDependsOnlyOnDraftAndNeverBecomesStop() {
        assertFalse(UiLogic.canSend(""))
        assertFalse(UiLogic.canSend("   "))
        assertTrue(UiLogic.canSend("hello"))
        assertTrue(UiLogic.canSend("typed while active"))
        assertTrue(DirectorState(running = false, pendingTriggers = 1).active)
        assertTrue(DirectorState(running = true, pendingTriggers = 0).active)
        assertFalse(DirectorState(running = false, pendingTriggers = 0).active)
    }

    @Test
    fun functionSheetHasOnlyTasksAndSettingsWithBadgeForRunningTasks() {
        assertEquals(listOf(FunctionItem.TASKS, FunctionItem.SETTINGS), UiLogic.functionItems)
        assertEquals(2, UiLogic.functionItems.size)
        val workers = listOf(
            WorkerSummary(id = "queued", status = "queued"),
            WorkerSummary(id = "running1", status = "running"),
            WorkerSummary(id = "running2", status = "running"),
            WorkerSummary(id = "idle", status = "idle"),
        )
        assertEquals(2, UiLogic.runningBadgeCount(workers))
        assertEquals(0, UiLogic.runningBadgeCount(workers.filter { it.status != "running" }))
        assertEquals(0, UiLogic.runningBadgeCount(emptyList()))
    }

    @Test
    fun workersSortByTimeDescendingAndSplitByActiveStatus() {
        val workers = listOf(
            WorkerSummary(id = "z", status = "idle", updatedAt = 2000),
            WorkerSummary(id = "a", status = "running", updatedAt = 1000),
            WorkerSummary(id = "m", status = "running", updatedAt = 3000),
            WorkerSummary(id = "old", status = "failed"),
            WorkerSummary(id = "queued", status = "queued"),
            WorkerSummary(id = "cancelled", status = "cancelled"),
            WorkerSummary(id = "interrupted", status = "interrupted"),
        )
        assertEquals(listOf("m", "z", "a", "old", "queued", "cancelled", "interrupted"), UiLogic.orderWorkers(workers).map { it.id })
        assertEquals(listOf("m", "a", "queued"), UiLogic.currentWorkers(workers).map { it.id })
        assertEquals(listOf("z", "old", "cancelled", "interrupted"), UiLogic.historyWorkers(workers).map { it.id })
        assertEquals(workers.size, UiLogic.currentWorkers(workers).size + UiLogic.historyWorkers(workers).size)

        val withCreated = listOf(
            WorkerSummary(id = "older-created", status = "idle", createdAt = 1000, updatedAt = 9000, finishedAt = 9000),
            WorkerSummary(id = "newest-created", status = "idle", createdAt = 5000, updatedAt = 5000, finishedAt = 5100),
            WorkerSummary(id = "mid-created", status = "idle", createdAt = 3000, updatedAt = 8000),
        )
        assertEquals(
            listOf("newest-created", "mid-created", "older-created"),
            UiLogic.historyWorkers(withCreated).map { it.id },
        )
        assertEquals("older-created", withCreated.first().id)
    }

    @Test
    fun historyPaginationUsesFiveRecordPagesAndClampsOutOfRangePages() {
        val history = (1..12).map { index -> WorkerSummary(id = "w$index", status = "idle") }
        assertEquals(3, UiLogic.historyPageCount(history))
        assertEquals(listOf("w1", "w2", "w3", "w4", "w5"), UiLogic.historyPage(history, 1).map { it.id })
        assertEquals(listOf("w6", "w7", "w8", "w9", "w10"), UiLogic.historyPage(history, 2).map { it.id })
        assertEquals(listOf("w11", "w12"), UiLogic.historyPage(history, 3).map { it.id })
        assertEquals(listOf("w1", "w2", "w3", "w4", "w5"), UiLogic.historyPage(history, 0).map { it.id })
        assertEquals(listOf("w11", "w12"), UiLogic.historyPage(history, 99).map { it.id })
        assertEquals(1, UiLogic.historyPageCount(emptyList()))
        assertEquals(emptyList<WorkerSummary>(), UiLogic.historyPage(emptyList(), 1))
    }

    @Test
    fun builtInAgentsKeepNodeOrderAndBlankIdsAreHidden() {
        val agents = listOf(
            NodeAgent(id = "small", name = "Small Worker", tier = "small", executor = "builtin"),
            NodeAgent(id = "", name = "Invalid"),
        )
        assertEquals(listOf("small"), UiLogic.visibleAgents(agents).map { it.id })
    }

    @Test
    fun routeCodecRoundTripsCurrentRoutesAndFallsBackLegacyConfigRoutes() {
        val routes = listOf(
            AppRoute.Chat,
            AppRoute.Tasks,
            AppRoute.WorkerDetail("w1"),
            AppRoute.Settings,
            AppRoute.Agents,
            AppRoute.ChildAgents,
            AppRoute.ChildAgentGroup("builtin"),
            AppRoute.ChildAgentGroup("omp", "node-2"),
            AppRoute.ChildAgentDetail("small"),
            AppRoute.LargeModels,
            AppRoute.ProviderDetail("kimi-code"),
            AppRoute.ProviderDetail("opencode-go"),
            AppRoute.Agent,
            AppRoute.AgentModel,
            AppRoute.Wallpaper,
            AppRoute.Memory,
            AppRoute.Permissions,
            app.collab.Resources(),
            app.collab.Resources(workerId = "w1", nodeId = "node-2"),
            app.collab.ResourceCacheSettings,
            app.collab.ResourceImageViewer(sampleResourceItem()),
            app.collab.ResourceWebPreview(sampleResourceItem(kind = "web")),
            app.collab.ResourceTextPreview(sampleResourceItem(kind = "text")),
            AppRoute.Node,
            AppRoute.PairScanner,
        )
        for (route in routes) assertEquals(route, RouteCodec.decode(RouteCodec.encode(route)))
        assertNull(RouteCodec.parent(AppRoute.Chat))
        assertEquals(AppRoute.Chat, RouteCodec.parent(AppRoute.Tasks))
        assertEquals(AppRoute.Chat, RouteCodec.parent(AppRoute.WorkerDetail("w1")))
        assertEquals(AppRoute.Chat, RouteCodec.parent(AppRoute.Settings))
        assertEquals(AppRoute.Settings, RouteCodec.parent(AppRoute.Agents))
        assertEquals(AppRoute.Agents, RouteCodec.parent(AppRoute.ChildAgents))
        assertEquals(AppRoute.ChildAgents, RouteCodec.parent(AppRoute.ChildAgentGroup("builtin")))
        assertEquals(AppRoute.ChildAgents, RouteCodec.parent(AppRoute.ChildAgentDetail("small")))
        assertEquals(AppRoute.Settings, RouteCodec.parent(AppRoute.LargeModels))
        assertEquals(AppRoute.LargeModels, RouteCodec.parent(AppRoute.ProviderDetail("kimi-code")))
        assertEquals(AppRoute.Agents, RouteCodec.parent(AppRoute.Agent))
        assertEquals(AppRoute.Agent, RouteCodec.parent(AppRoute.AgentModel))
        assertEquals(AppRoute.Settings, RouteCodec.parent(AppRoute.Wallpaper))
        assertEquals(AppRoute.Settings, RouteCodec.parent(AppRoute.Memory))
        assertEquals(AppRoute.Settings, RouteCodec.parent(AppRoute.Permissions))
        assertEquals(AppRoute.Settings, RouteCodec.parent(app.collab.ResourceCacheSettings))
        assertEquals(AppRoute.Tasks, RouteCodec.parent(app.collab.Resources()))
        assertEquals(app.collab.Resources(), RouteCodec.parent(app.collab.ResourceImageViewer(sampleResourceItem())))
        assertEquals(AppRoute.Settings, RouteCodec.parent(AppRoute.Node))
        assertEquals(AppRoute.Node, RouteCodec.parent(AppRoute.PairScanner))
        assertEquals(AppRoute.Chat, RouteCodec.decode("unknown-route"))
        assertEquals(AppRoute.Settings, RouteCodec.decode("settings:about"))
        assertEquals(AppRoute.ChildAgents, RouteCodec.decode("settings:child-agents"))
        assertEquals(AppRoute.Agents, RouteCodec.decode("settings:agent-edit:custom"))
        assertEquals(AppRoute.Agents, RouteCodec.decode("settings:agents"))
        assertEquals(AppRoute.ChildAgents, RouteCodec.decode("settings:agents:children"))
        assertEquals(
            AppRoute.ChildAgentGroup("builtin"),
            RouteCodec.decode("settings:agents:children:group:builtin"),
        )
        assertEquals(
            AppRoute.ChildAgentGroup("omp", "node-2"),
            RouteCodec.decode("settings:agents:children:group:node-2:omp"),
        )
        assertEquals(AppRoute.ChildAgentDetail("small"), RouteCodec.decode("settings:agents:children:small"))
        assertEquals(AppRoute.Wallpaper, RouteCodec.decode("settings:wallpaper"))
        assertEquals(AppRoute.Memory, RouteCodec.decode("settings:memory"))
        assertEquals("settings:memory", RouteCodec.encode(AppRoute.Memory))
        assertEquals(AppRoute.Node, RouteCodec.decode("settings:node-config"))
        assertEquals(AppRoute.Node, RouteCodec.decode("settings:node-projects"))
        assertEquals(AppRoute.Node, RouteCodec.decode("settings:node-project:p1"))
        assertEquals(AppRoute.Node, RouteCodec.decode("settings:node-models"))
        assertEquals(AppRoute.Node, RouteCodec.decode("settings:node-devices"))
        assertEquals(AppRoute.Node, RouteCodec.decode("settings:node-logs"))
    }

    @Test
    fun childAgentDetailBackOriginFollowsEntryPageAndPreservesDetailChain() {
        assertEquals("settings:node", RouteCodec.childAgentOriginFor(AppRoute.Node, null))
        assertEquals(
            "settings:node",
            RouteCodec.childAgentOriginFor(AppRoute.ChildAgentDetail("small"), "settings:node"),
        )
        assertEquals(
            "settings:agents:children",
            RouteCodec.childAgentOriginFor(AppRoute.ChildAgents, "settings:node"),
        )
        assertEquals(
            "settings:agents:children:group:node-2:omp",
            RouteCodec.childAgentOriginFor(AppRoute.ChildAgentGroup("omp", "node-2"), "settings:node"),
        )
        assertEquals(
            "settings:agents:children:group:builtin",
            RouteCodec.childAgentOriginFor(
                AppRoute.ChildAgentDetail("small"),
                "settings:agents:children:group:builtin",
            ),
        )
        assertEquals(
            "settings:agents:children",
            RouteCodec.childAgentOriginFor(AppRoute.ChildAgentDetail("small"), null),
        )
        assertEquals(
            "settings:agents:children",
            RouteCodec.childAgentOriginFor(AppRoute.ChildAgentDetail("small"), "chat"),
        )
        // Existing route-codec wire strings remain unchanged.
        assertEquals("settings:agents:children:small", RouteCodec.encode(AppRoute.ChildAgentDetail("small")))
        assertEquals(
            "settings:agents:children:group:builtin",
            RouteCodec.encode(AppRoute.ChildAgentGroup("builtin")),
        )
        assertEquals(
            "settings:agents:children:group:node-2:omp",
            RouteCodec.encode(AppRoute.ChildAgentGroup("omp", "node-2")),
        )
        assertEquals("settings:node", RouteCodec.encode(AppRoute.Node))
        assertEquals(AppRoute.ChildAgentDetail("small"), RouteCodec.decode("settings:agents:children:small"))
        assertEquals(AppRoute.Node, RouteCodec.decode("settings:node"))
    }

    @Test
    fun uiSyncStatusIgnoresClockOnlyTicksUntilVisibleStateOrIdentityChanges() {
        val paired = PairedNode(
            nodeId = "node-1",
            key = TEST_CHANNEL_KEY,
            endpoints = listOf(testLanEndpoint("192.168.1.20", 7443)),

            nodeName = "Node One",
            deviceId = "device-1",
            token = "token-1",
            pairedAt = 1,
        )
        val base = SyncStatus(syncing = false, connected = true, lastSyncedAt = 100, lastError = null)
        val clockTick = base.copy(lastSyncedAt = 200)
        assertEquals(base, mergeUiSyncStatus(paired, base, paired, clockTick))
        assertEquals(clockTick.copy(connected = false), mergeUiSyncStatus(paired, base, paired, clockTick.copy(connected = false)))
        assertEquals(clockTick.copy(syncing = true), mergeUiSyncStatus(paired, base, paired, clockTick.copy(syncing = true)))
        assertEquals(clockTick.copy(lastError = "offline"), mergeUiSyncStatus(paired, base, paired, clockTick.copy(lastError = "offline")))
        assertEquals(
            clockTick,
            mergeUiSyncStatus(paired, base, paired.copy(deviceId = "device-2"), clockTick),
        )
        assertEquals(clockTick, mergeUiSyncStatus(null, base, paired, clockTick))
    }

    @Test
    fun streamingCoalescesIntoOneTimelineItemWithoutDuplicatingPersistedFinal() {
        val messages = listOf(
            TimelineMessageEntity(id = "u1", role = "user", content = "hi", createdAt = 1, status = "complete"),
        )
        val streaming = UiLogic.mergeTimeline(messages, "partial answer")
        assertEquals(2, streaming.size)
        assertEquals("partial answer", streaming.last().content)
        assertTrue(streaming.last().streaming)
        assertEquals(UiLogic.STREAMING_ITEM_ID, streaming.last().id)
        assertEquals(1, UiLogic.mergeTimeline(messages, "").size)
        assertEquals(1, UiLogic.mergeTimeline(messages, "   \n ").size)
        assertTrue(UiLogic.mergeTimeline(emptyList(), "").isEmpty())
        val persisted = messages + TimelineMessageEntity(
            id = "a1", role = "assistant", content = "partial answer", createdAt = 2, status = "complete",
        )
        assertEquals(2, UiLogic.mergeTimeline(persisted, "partial answer").size)
        assertTrue(UiLogic.mergeTimeline(persisted, "partial answer").none { it.streaming })
    }

    @Test
    fun activeReplyFollowsPendingStreamingToolCompletionAndCancellation() {
        val user = TimelineMessageEntity(
            id = "p1", role = ChatStore.ROLE_USER, content = "hello", createdAt = 1, status = ChatStore.STATUS_COMPLETE,
        )
        val activeId = "assistant:p1:0"
        val pending = UiLogic.mergeTimeline(
            messages = listOf(user), streamingText = "", directorActive = true,
            directorPhase = DirectorPhase.THINKING, activeAssistantId = activeId,
        )
        assertEquals(2, pending.size)
        assertEquals(activeId, pending.last().id)
        assertEquals("", pending.last().content)
        assertEquals(DirectorPhase.THINKING, pending.last().activePhase)
        val streaming = UiLogic.mergeTimeline(
            messages = listOf(user), streamingText = "Partial answer", directorActive = true,
            directorPhase = DirectorPhase.RESPONDING, activeAssistantId = activeId,
        )
        assertEquals("Partial answer", streaming.last().content)
        assertEquals(DirectorPhase.RESPONDING, streaming.last().activePhase)
        val persisted = user.copy(id = activeId, role = ChatStore.ROLE_ASSISTANT, content = "Partial answer", createdAt = 2)
        val callingTools = UiLogic.mergeTimeline(
            messages = listOf(user, persisted), streamingText = "", directorActive = true,
            directorPhase = DirectorPhase.TOOL_CALLING, activeAssistantId = activeId,
        )
        assertEquals(2, callingTools.size)
        assertEquals(activeId, callingTools.last().id)
        assertEquals(DirectorPhase.TOOL_CALLING, callingTools.last().activePhase)
        assertNull(UiLogic.mergeTimeline(listOf(user, persisted), "").last().activePhase)
        val stopped = persisted.copy(id = "stopped:assistant:p1:0", status = ChatStore.STATUS_STOPPED)
        val cancelled = UiLogic.mergeTimeline(listOf(user, stopped), "")
        assertEquals(ChatStore.STATUS_STOPPED, cancelled.last().status)
        assertNull(cancelled.last().activePhase)
        assertTrue(cancelled.none { it.id == UiLogic.STREAMING_ITEM_ID })
    }

    @Test
    fun sameTextNonCompleteRowNeverSuppressesLiveStreaming() {
        val stopped = TimelineMessageEntity(
            id = "stopped:assistant:p1:0", role = "assistant", content = "partial answer", createdAt = 2, status = "stopped",
        )
        val error = stopped.copy(id = "error:p1", status = "error")
        val complete = stopped.copy(id = "assistant:p1:0", status = "complete")
        for (row in listOf(stopped, error)) {
            val merged = UiLogic.mergeTimeline(listOf(row), "partial answer")
            assertEquals(2, merged.size)
            assertTrue(merged.last().streaming)
            assertEquals(UiLogic.STREAMING_ITEM_ID, merged.last().id)
        }
        assertEquals(2, UiLogic.mergeTimeline(listOf(complete.copy(content = "earlier answer")), "partial answer").size)
        assertEquals(1, UiLogic.mergeTimeline(listOf(complete), "partial answer").size)
    }

    @Test
    fun workerCompletionNoticeIsAVisibleEventRowThatKeepsStreamingOrder() {
        val notice = TimelineMessageEntity(
            id = "ack:worker_done:w1:0:idle",
            role = ChatStore.ROLE_EVENT,
            content = "Builder",
            createdAt = 5,
            status = "complete",
            kind = ChatStore.KIND_WORKER_EVENT,
            refId = "w1",
        )
        val merged = UiLogic.mergeTimeline(listOf(notice), "Worker finished.")
        assertEquals(2, merged.size)
        val item = merged.first()
        assertEquals(ChatStore.ROLE_EVENT, item.role)
        assertEquals(ChatStore.KIND_WORKER_EVENT, item.kind)
        assertEquals("Builder", item.content)
        assertEquals("w1", item.refId)
        assertTrue(merged.last().streaming)
    }

    @Test
    fun nodeAwareRoutesRoundTripAndKeepLegacyDecode() {
        val workerRoute = AppRoute.WorkerDetail("w1", "node-2")
        val groupRoute = AppRoute.ChildAgentGroup("omp", "node-2")
        val detailRoute = AppRoute.ChildAgentDetail("small", "node-2")
        assertEquals("worker:node-2:w1", RouteCodec.encode(workerRoute))
        assertEquals("settings:agents:children:node-2:small", RouteCodec.encode(detailRoute))
        assertEquals("settings:agents:children:group:node-2:omp", RouteCodec.encode(groupRoute))
        assertEquals(workerRoute, RouteCodec.decode(RouteCodec.encode(workerRoute)))
        assertEquals(groupRoute, RouteCodec.decode(RouteCodec.encode(groupRoute)))
        assertEquals(detailRoute, RouteCodec.decode(RouteCodec.encode(detailRoute)))
        assertEquals(AppRoute.WorkerDetail("w1"), RouteCodec.decode("worker:w1"))
        assertEquals(AppRoute.ChildAgentDetail("small"), RouteCodec.decode("settings:agents:children:small"))
        assertEquals(AppRoute.Chat, RouteCodec.parent(workerRoute))
        assertEquals(AppRoute.ChildAgents, RouteCodec.parent(groupRoute))
        assertEquals(AppRoute.ChildAgents, RouteCodec.parent(detailRoute))
        assertEquals("settings:agents:children", RouteCodec.childAgentOriginFor(detailRoute, null))
        assertEquals("settings:node", RouteCodec.childAgentOriginFor(detailRoute, "settings:node"))
        assertEquals("settings:agents:children:group:node-2:omp", RouteCodec.childAgentOriginFor(groupRoute, null))
    }

    @Test
    fun uiStateCarriesNodeLabelsWorkersAndMultiNodeMaps() {
        val first = PairedNode(
            nodeId = "node-1",
            nodeName = "Studio",
            key = TEST_CHANNEL_KEY,
            endpoints = listOf(testLanEndpoint()),
            deviceId = "device-1",
            token = "token-1",
            pairedAt = 1,
        )
        val second = first.copy(nodeId = "node-2", nodeName = "Laptop", deviceId = "device-2", token = "token-2")
        val (agents, projects) = buildNodeItems(
            pairedNodes = listOf(first, second),
            agentsByNode = mapOf(
                "node-2" to listOf(NodeAgent(id = "omp-small", name = "omp Small", tier = "small", executor = "omp")),
                "node-1" to listOf(NodeAgent(id = "small", name = "Small Worker", tier = "small", executor = "builtin")),
                "ghost" to listOf(NodeAgent(id = "ghost", name = "Ghost")),
            ),
            projectsByNode = mapOf(
                "node-1" to listOf(ProjectInfo("p1", "App")),
                "node-2" to listOf(ProjectInfo("p2", "Other")),
            ),
        )
        assertEquals(listOf("node-1:small", "node-2:omp-small"), agents.map { "${it.nodeId}:${it.agent.id}" })
        assertEquals(listOf("Studio", "Laptop"), agents.map { it.nodeName })
        assertEquals("small", agents[0].id)
        assertEquals(listOf("Studio", "Laptop"), projects.map { it.nodeName })
        assertEquals("p1", projects[0].id)

        val worker = WorkerSummary(id = "w1", name = "Worker", status = "running")
        val state = CollabUiState(
            pairedNodes = listOf(first, second),
            workerNodeIds = mapOf("w1" to "node-2"),
            workers = listOf(worker),
            nodeInfoByNode = mapOf("node-2" to NodeInfo(nodeId = "node-2", nodeName = "Laptop")),
            agents = agents,
            projects = projects,
        )
        assertEquals("node-2", state.workerNodeId("w1"))
        assertEquals(worker, state.worker("w1", "node-2"))
        assertNull(state.worker("w1", "node-1"))
        assertEquals("Laptop", state.nodeName("node-2"))
        assertEquals("Laptop", state.nodeLabel("node-2"))
        assertEquals("node-9", state.nodeLabel("node-9")?.takeIf { it.length <= 8 })
        assertEquals(listOf("small", "omp-small"), UiLogic.visibleNodeAgents(state.agents).map { it.id })
    }

    @Test
    fun nodeStatusMergeKeepsPreviousOnClockTicksAndDropsUnpairedNodes() {
        val first = PairedNode(
            nodeId = "node-1",
            nodeName = "Studio",
            key = TEST_CHANNEL_KEY,
            endpoints = listOf(testLanEndpoint()),
            deviceId = "device-1",
            token = "token-1",
            pairedAt = 1,
        )
        val second = first.copy(nodeId = "node-2", nodeName = "Laptop", deviceId = "device-2")
        val base = SyncStatus(connected = true, lastSyncedAt = 100)
        val previous = CollabUiState(
            pairedNodes = listOf(first, second),
            syncStatusByNode = mapOf("node-1" to base, "node-2" to base),
        )
        val tick = base.copy(lastSyncedAt = 200)
        val merged = mergeNodeStatuses(previous, listOf(first, second), mapOf("node-1" to tick, "node-2" to tick))
        assertEquals(base, merged["node-1"])
        assertEquals(base, merged["node-2"])

        val changed = mergeNodeStatuses(
            previous.copy(pairedNodes = listOf(first)),
            listOf(first),
            mapOf("node-1" to tick.copy(connected = false), "node-2" to tick),
        )
        assertEquals(setOf("node-1"), changed.keys)
        assertEquals(tick.copy(connected = false), changed["node-1"])

        val cleared = previous.copy(workerNodeIds = mapOf("w1" to "node-1")).clearedAfterReset(false)
        assertTrue(cleared.pairedNodes.isEmpty())
        assertTrue(cleared.syncStatusByNode.isEmpty())
        assertTrue(cleared.nodeInfoByNode.isEmpty())
        assertTrue(cleared.nodeRoutes.isEmpty())
        assertTrue(cleared.workerNodeIds.isEmpty())
        assertTrue(cleared.agents.isEmpty())
        assertTrue(cleared.projects.isEmpty())
    }

}

private fun sampleResourceItem(kind: String = "image") = app.collab.model.ResourceItem(
    id = "abc123def456",
    workerId = "w1",
    nodeId = "node-test",
    name = "pic.png",
    relPath = "pic.png",
    kind = kind,
    mime = "image/png",
    sizeBytes = 2048,
    modifiedAt = 1700000000000L,
)
