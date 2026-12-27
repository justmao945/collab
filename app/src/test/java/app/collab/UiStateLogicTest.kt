package app.collab

import app.collab.data.ChatStore
import app.collab.db.TimelineMessageEntity
import app.collab.director.DirectorPhase
import app.collab.director.DirectorState
import app.collab.model.NodeAgent
import app.collab.model.PairedNode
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
    fun workersStayInAuthoritativeOrderAndSplitByActiveStatus() {
        val workers = listOf(
            WorkerSummary(id = "z", status = "idle", updatedAt = 2000),
            WorkerSummary(id = "a", status = "running", updatedAt = 1000),
            WorkerSummary(id = "m", status = "running", updatedAt = 3000),
            WorkerSummary(id = "old", status = "failed"),
            WorkerSummary(id = "queued", status = "queued"),
            WorkerSummary(id = "cancelled", status = "cancelled"),
            WorkerSummary(id = "interrupted", status = "interrupted"),
        )
        assertEquals(listOf("z", "a", "m", "old", "queued", "cancelled", "interrupted"), UiLogic.orderWorkers(workers).map { it.id })
        assertEquals(listOf("a", "m", "queued"), UiLogic.currentWorkers(workers).map { it.id })
        assertEquals(listOf("z", "old", "cancelled", "interrupted"), UiLogic.historyWorkers(workers).map { it.id })
        assertEquals(workers.size, UiLogic.currentWorkers(workers).size + UiLogic.historyWorkers(workers).size)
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
            NodeAgent(id = "task", name = "Task"),
            NodeAgent(id = "", name = "Invalid"),
        )
        assertEquals(listOf("task"), UiLogic.visibleAgents(agents).map { it.id })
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
            AppRoute.ChildAgentDetail("task"),
            AppRoute.LargeModels,
            AppRoute.ProviderDetail("kimi-code"),
            AppRoute.ProviderDetail("opencode-go"),
            AppRoute.Agent,
            AppRoute.AgentModel,
            AppRoute.Wallpaper,
            AppRoute.Node,
            AppRoute.PairScanner,
        )
        for (route in routes) assertEquals(route, RouteCodec.decode(RouteCodec.encode(route)))
        assertNull(RouteCodec.parent(AppRoute.Chat))
        assertEquals(AppRoute.Chat, RouteCodec.parent(AppRoute.Tasks))
        assertEquals(AppRoute.Tasks, RouteCodec.parent(AppRoute.WorkerDetail("w1")))
        assertEquals(AppRoute.Chat, RouteCodec.parent(AppRoute.Settings))
        assertEquals(AppRoute.Settings, RouteCodec.parent(AppRoute.Agents))
        assertEquals(AppRoute.Agents, RouteCodec.parent(AppRoute.ChildAgents))
        assertEquals(AppRoute.ChildAgents, RouteCodec.parent(AppRoute.ChildAgentDetail("task")))
        assertEquals(AppRoute.Settings, RouteCodec.parent(AppRoute.LargeModels))
        assertEquals(AppRoute.LargeModels, RouteCodec.parent(AppRoute.ProviderDetail("kimi-code")))
        assertEquals(AppRoute.Agents, RouteCodec.parent(AppRoute.Agent))
        assertEquals(AppRoute.Agent, RouteCodec.parent(AppRoute.AgentModel))
        assertEquals(AppRoute.Settings, RouteCodec.parent(AppRoute.Wallpaper))
        assertEquals(AppRoute.Settings, RouteCodec.parent(AppRoute.Node))
        assertEquals(AppRoute.Node, RouteCodec.parent(AppRoute.PairScanner))
        assertEquals(AppRoute.Chat, RouteCodec.decode("unknown-route"))
        assertEquals(AppRoute.ChildAgents, RouteCodec.decode("settings:child-agents"))
        assertEquals(AppRoute.Agents, RouteCodec.decode("settings:agent-edit:custom"))
        assertEquals(AppRoute.Agents, RouteCodec.decode("settings:agents"))
        assertEquals(AppRoute.ChildAgents, RouteCodec.decode("settings:agents:children"))
        assertEquals(AppRoute.ChildAgentDetail("task"), RouteCodec.decode("settings:agents:children:task"))
        assertEquals(AppRoute.Wallpaper, RouteCodec.decode("settings:wallpaper"))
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
            RouteCodec.childAgentOriginFor(AppRoute.ChildAgentDetail("task"), "settings:node"),
        )
        assertEquals(
            "settings:agents:children",
            RouteCodec.childAgentOriginFor(AppRoute.ChildAgents, "settings:node"),
        )
        assertEquals(
            "settings:agents:children",
            RouteCodec.childAgentOriginFor(AppRoute.ChildAgentDetail("task"), null),
        )
        assertEquals(
            "settings:agents:children",
            RouteCodec.childAgentOriginFor(AppRoute.ChildAgentDetail("task"), "chat"),
        )
        assertEquals(AppRoute.Node, RouteCodec.childAgentBackParent("settings:node"))
        assertEquals(AppRoute.ChildAgents, RouteCodec.childAgentBackParent("settings:agents:children"))
        // Missing or invalid saved origin restores safely to the child-agents list.
        assertEquals(AppRoute.ChildAgents, RouteCodec.childAgentBackParent(null))
        assertEquals(AppRoute.ChildAgents, RouteCodec.childAgentBackParent("chat"))
        // Existing route-codec wire strings remain unchanged.
        assertEquals("settings:agents:children:task", RouteCodec.encode(AppRoute.ChildAgentDetail("task")))
        assertEquals("settings:node", RouteCodec.encode(AppRoute.Node))
        assertEquals(AppRoute.ChildAgentDetail("task"), RouteCodec.decode("settings:agents:children:task"))
        assertEquals(AppRoute.Node, RouteCodec.decode("settings:node"))
    }

    @Test
    fun uiSyncStatusIgnoresClockOnlyTicksUntilVisibleStateOrIdentityChanges() {
        val paired = PairedNode(
            nodeId = "node-1",
            origin = "http://192.168.1.20:7443",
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
}
