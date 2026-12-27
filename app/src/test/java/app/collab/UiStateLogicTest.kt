package app.collab

import app.collab.db.TimelineMessageEntity
import app.collab.data.ChatStore
import app.collab.director.DirectorPhase
import app.collab.director.DirectorState
import app.collab.model.ChildProfile
import app.collab.model.ModelInfo
import app.collab.model.WorkerSnapshot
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
        // Queued/running activity no longer changes the send action or blocks new prompts.
        assertTrue(DirectorState(running = false, pendingTriggers = 1).active)
        assertTrue(DirectorState(running = true, pendingTriggers = 0).active)
        assertFalse(DirectorState(running = false, pendingTriggers = 0).active)
    }

    @Test
    fun functionSheetHasOnlyTasksAndSettingsWithBadgeForRunningTasks() {
        assertEquals(
            listOf(FunctionItem.TASKS, FunctionItem.SETTINGS),
            UiLogic.functionItems,
        )
        assertEquals(2, UiLogic.functionItems.size)
        val workers = listOf(
            WorkerSnapshot(id = "queued", status = "queued", createdAt = 1),
            WorkerSnapshot(id = "running1", status = "running", createdAt = 2),
            WorkerSnapshot(id = "running2", status = "running", createdAt = 3),
            WorkerSnapshot(id = "idle", status = "idle", createdAt = 4),
        )
        assertEquals(2, UiLogic.runningBadgeCount(workers))
        assertEquals(0, UiLogic.runningBadgeCount(workers.filter { it.status != "running" }))
        assertEquals(0, UiLogic.runningBadgeCount(emptyList()))
    }

    @Test
    fun workersStayInAuthoritativeCreationOrderRegardlessOfStatusOrTimestamps() {
        // Order is authoritative Agent Node/cache order, including same-millisecond timestamps where
        // id order may differ from nanosecond creation order; status updates never reorder.
        val workers = listOf(
            WorkerSnapshot(id = "z", status = "idle", createdAt = 1000, updatedAt = 2000),
            WorkerSnapshot(id = "a", status = "running", createdAt = 1000, updatedAt = 1000),
            WorkerSnapshot(id = "m", status = "running", createdAt = 1000, updatedAt = 3000),
            WorkerSnapshot(id = "old", status = "failed", createdAt = 5, updatedAt = 5),
        )
        assertEquals(
            listOf("z", "a", "m", "old"),
            UiLogic.orderWorkers(workers).map { it.id },
        )
    }

    @Test
    fun currentAndHistoryWorkersSplitWithoutReorderingCreationOrder() {
        val workers = listOf(
            WorkerSnapshot(id = "queued", status = "queued", createdAt = 1),
            WorkerSnapshot(id = "done", status = "idle", createdAt = 2),
            WorkerSnapshot(id = "running", status = "running", createdAt = 3),
            WorkerSnapshot(id = "failed", status = "failed", createdAt = 4),
            WorkerSnapshot(id = "cancelled", status = "cancelled", createdAt = 5),
            WorkerSnapshot(id = "interrupted", status = "interrupted", createdAt = 6),
        )
        assertEquals(
            listOf("queued", "running"),
            UiLogic.currentWorkers(workers).map { it.id },
        )
        assertEquals(
            listOf("done", "failed", "cancelled", "interrupted"),
            UiLogic.historyWorkers(workers).map { it.id },
        )
        assertEquals(workers.size, UiLogic.currentWorkers(workers).size + UiLogic.historyWorkers(workers).size)
    }

    @Test
    fun historyPaginationUsesCraftFiveRecordPagesAndClampsOutOfRangePages() {
        val history = (1..12).map { index ->
            WorkerSnapshot(id = "w$index", status = "idle", createdAt = index.toLong())
        }
        assertEquals(3, UiLogic.historyPageCount(history))
        assertEquals(listOf("w1", "w2", "w3", "w4", "w5"), UiLogic.historyPage(history, 1).map { it.id })
        assertEquals(listOf("w6", "w7", "w8", "w9", "w10"), UiLogic.historyPage(history, 2).map { it.id })
        assertEquals(listOf("w11", "w12"), UiLogic.historyPage(history, 3).map { it.id })
        assertEquals(listOf("w1", "w2", "w3", "w4", "w5"), UiLogic.historyPage(history, 0).map { it.id })
        assertEquals(listOf("w11", "w12"), UiLogic.historyPage(history, 99).map { it.id })
        assertEquals(1, UiLogic.historyPageCount(emptyList()))
        assertEquals(emptyList<WorkerSnapshot>(), UiLogic.historyPage(emptyList(), 1))
    }

    @Test
    fun profilesFilterArchivedAndModelEffortDisplayIncludesBoth() {
        val profiles = listOf(
            ChildProfile(id = "z", name = "zeta", modelAlias = "kimi", effort = "high"),
            ChildProfile(id = "a", name = "Alpha", modelAlias = "kimi", effort = ""),
            ChildProfile(id = "arch", name = "Archived", archived = true),
        )
        assertEquals(listOf("a", "z"), UiLogic.visibleProfiles(profiles).map { it.id })
        val model = ModelInfo(
            alias = "kimi",
            name = "Kimi K2",
            provider = "kimi",
            modelId = "k2",
            efforts = listOf("low", "high"),
            defaultEffort = "low",
        )
        assertEquals(listOf("", "low", "high"), UiLogic.profileEffortOptions(model, ""))
        assertEquals(listOf("", "low", "high", "max"), UiLogic.profileEffortOptions(model, "max"))
        assertEquals(listOf(""), UiLogic.profileEffortOptions(null, ""))
        assertEquals("Kimi K2 · high", UiLogic.modelEffortText("kimi", "Kimi K2", "high", listOf(model)))
        assertEquals("Kimi K2 · low", UiLogic.modelEffortText("kimi", null, "", listOf(model)))
        assertEquals("custom · max", UiLogic.modelEffortText("custom", null, "max", listOf(model)))
    }

    @Test
    fun routeCodecRoundTripsAndParentNavigationIsDeterministic() {
        val routes = listOf(
            AppRoute.Chat,
            AppRoute.Tasks,
            AppRoute.WorkerDetail("w1"),
            AppRoute.Settings,
            AppRoute.Agents,
            AppRoute.LargeModels,
            AppRoute.ProviderDetail("kimi-code"),
            AppRoute.ProviderDetail("opencode-go"),
            AppRoute.Agent,
            AppRoute.AgentModel,
            AppRoute.ChildAgents,
            AppRoute.ChildProfileEdit(null),
            AppRoute.ChildProfileEdit("p1"),
            AppRoute.Node,
            AppRoute.NodeProjects,
            AppRoute.NodeProjectEdit(null),
            AppRoute.NodeProjectEdit("p1"),
            AppRoute.NodeModels,
            AppRoute.NodeModelEdit(null),
            AppRoute.NodeModelEdit("m1"),
            AppRoute.NodeProviders,
            AppRoute.NodeConfig,
            AppRoute.NodeDevices,
            AppRoute.NodeLogs,
            AppRoute.PairScanner,
        )
        for (route in routes) {
            assertEquals(route, RouteCodec.decode(RouteCodec.encode(route)))
        }
        assertNull(RouteCodec.parent(AppRoute.Chat))
        assertEquals(AppRoute.Chat, RouteCodec.parent(AppRoute.Tasks))
        assertEquals(AppRoute.Tasks, RouteCodec.parent(AppRoute.WorkerDetail("w1")))
        assertEquals(AppRoute.Chat, RouteCodec.parent(AppRoute.Settings))
        assertEquals(AppRoute.Settings, RouteCodec.parent(AppRoute.Agents))
        assertEquals(AppRoute.Settings, RouteCodec.parent(AppRoute.LargeModels))
        assertEquals(AppRoute.LargeModels, RouteCodec.parent(AppRoute.ProviderDetail("kimi-code")))
        assertEquals(AppRoute.Agents, RouteCodec.parent(AppRoute.Agent))
        assertEquals(AppRoute.Agent, RouteCodec.parent(AppRoute.AgentModel))
        assertEquals(AppRoute.Agents, RouteCodec.parent(AppRoute.ChildAgents))
        assertEquals(AppRoute.ChildAgents, RouteCodec.parent(AppRoute.ChildProfileEdit(null)))
        assertEquals(AppRoute.Settings, RouteCodec.parent(AppRoute.Node))
        assertEquals(AppRoute.Node, RouteCodec.parent(AppRoute.NodeProjects))
        assertEquals(AppRoute.NodeProjects, RouteCodec.parent(AppRoute.NodeProjectEdit(null)))
        assertEquals(AppRoute.NodeProjects, RouteCodec.parent(AppRoute.NodeProjectEdit("p1")))
        assertEquals(AppRoute.Node, RouteCodec.parent(AppRoute.NodeModels))
        assertEquals(AppRoute.NodeModels, RouteCodec.parent(AppRoute.NodeModelEdit(null)))
        assertEquals(AppRoute.NodeModels, RouteCodec.parent(AppRoute.NodeModelEdit("m1")))
        assertEquals(AppRoute.Node, RouteCodec.parent(AppRoute.NodeProviders))
        assertEquals(AppRoute.Node, RouteCodec.parent(AppRoute.NodeConfig))
        assertEquals(AppRoute.Node, RouteCodec.parent(AppRoute.NodeDevices))
        assertEquals(AppRoute.Node, RouteCodec.parent(AppRoute.NodeLogs))
        assertEquals(AppRoute.Node, RouteCodec.parent(AppRoute.PairScanner))
        assertEquals(AppRoute.Chat, RouteCodec.decode("unknown-route"))
        assertEquals(AppRoute.Chat, RouteCodec.decode("documents"))
        assertEquals(AppRoute.Chat, RouteCodec.decode("docpreview:d1"))
        assertEquals(AppRoute.Chat, RouteCodec.decode("docedit:d1"))
    }

    @Test
    fun streamingCoalescesIntoOneTimelineItemWithoutDuplicatingPersistedFinal() {
        val messages = listOf(
            TimelineMessageEntity(
                id = "u1",
                role = "user",
                content = "hi",
                createdAt = 1,
                status = "complete",
            ),
        )
        val streaming = UiLogic.mergeTimeline(messages, "partial answer")
        assertEquals(2, streaming.size)
        val temp = streaming.last()
        assertTrue(temp.streaming)
        assertEquals("partial answer", temp.content)
        assertEquals("__streaming__", temp.id)

        // Blank or absent streaming text never adds a row (and never a reasoning-only bubble).
        assertEquals(1, UiLogic.mergeTimeline(messages, "").size)
        assertEquals(1, UiLogic.mergeTimeline(messages, "   \n ").size)
        assertTrue(UiLogic.mergeTimeline(emptyList(), "").isEmpty())

        // Only the final persisted assistant row for the same text replaces the streaming row.
        val persisted = messages + TimelineMessageEntity(
            id = "a1",
            role = "assistant",
            content = "partial answer",
            createdAt = 2,
            status = "complete",
        )
        assertEquals(2, UiLogic.mergeTimeline(persisted, "partial answer").size)
        assertTrue(UiLogic.mergeTimeline(persisted, "partial answer").none { it.streaming })
    }

    @Test
    fun activeReplyFollowsPendingStreamingToolCompletionAndCancellation() {
        val user = TimelineMessageEntity(
            id = "p1",
            role = ChatStore.ROLE_USER,
            content = "hello",
            createdAt = 1,
            status = ChatStore.STATUS_COMPLETE,
        )
        val activeId = "assistant:p1:0"
        val pending = UiLogic.mergeTimeline(
            messages = listOf(user),
            streamingText = "",
            directorActive = true,
            directorPhase = DirectorPhase.THINKING,
            activeAssistantId = activeId,
        )
        assertEquals(2, pending.size)
        assertEquals(activeId, pending.last().id)
        assertEquals("", pending.last().content)
        assertEquals(DirectorPhase.THINKING, pending.last().activePhase)

        val streaming = UiLogic.mergeTimeline(
            messages = listOf(user),
            streamingText = "Partial answer",
            directorActive = true,
            directorPhase = DirectorPhase.RESPONDING,
            activeAssistantId = activeId,
        )
        assertEquals(2, streaming.size)
        assertEquals(activeId, streaming.last().id)
        assertEquals("Partial answer", streaming.last().content)
        assertEquals(DirectorPhase.RESPONDING, streaming.last().activePhase)

        val persisted = user.copy(
            id = activeId,
            role = ChatStore.ROLE_ASSISTANT,
            content = "Partial answer",
            createdAt = 2,
        )
        val callingTools = UiLogic.mergeTimeline(
            messages = listOf(user, persisted),
            streamingText = "",
            directorActive = true,
            directorPhase = DirectorPhase.TOOL_CALLING,
            activeAssistantId = activeId,
        )
        assertEquals("tool phase must decorate the same persisted reply, not add a row", 2, callingTools.size)
        assertEquals(activeId, callingTools.last().id)
        assertEquals("Partial answer", callingTools.last().content)
        assertEquals(DirectorPhase.TOOL_CALLING, callingTools.last().activePhase)

        val completed = UiLogic.mergeTimeline(listOf(user, persisted), "")
        assertEquals(2, completed.size)
        assertEquals(null, completed.last().activePhase)

        val stopped = persisted.copy(
            id = "stopped:assistant:p1:0",
            status = ChatStore.STATUS_STOPPED,
        )
        val cancelled = UiLogic.mergeTimeline(listOf(user, stopped), "")
        assertEquals(2, cancelled.size)
        assertEquals(ChatStore.STATUS_STOPPED, cancelled.last().status)
        assertEquals(null, cancelled.last().activePhase)
        assertTrue(cancelled.none { it.id == UiLogic.STREAMING_ITEM_ID })
    }

    @Test
    fun sameTextNonCompleteRowNeverSuppressesLiveStreaming() {
        val stopped = TimelineMessageEntity(
            id = "stopped:assistant:p1:0",
            role = "assistant",
            content = "partial answer",
            createdAt = 2,
            status = "stopped",
        )
        val error = stopped.copy(id = "error:p1", status = "error")
        val complete = stopped.copy(id = "assistant:p1:0", status = "complete")
        for (row in listOf(stopped, error)) {
            val merged = UiLogic.mergeTimeline(listOf(row), "partial answer")
            assertEquals(2, merged.size)
            assertTrue("${row.status} row must not hide live streaming", merged.last().streaming)
            assertEquals("__streaming__", merged.last().id)
        }
        // A persisted complete row with different text also keeps the live streaming row.
        val otherComplete = complete.copy(content = "earlier answer")
        val mergedOther = UiLogic.mergeTimeline(listOf(otherComplete), "partial answer")
        assertEquals(2, mergedOther.size)
        assertTrue(mergedOther.last().streaming)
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
        assertTrue("live streaming follows the notice", merged.last().streaming)
    }
}
