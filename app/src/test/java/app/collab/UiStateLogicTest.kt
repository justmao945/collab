package app.collab

import app.collab.db.TimelineMessageEntity
import app.collab.data.ChatStore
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
    fun composerActionFollowsBlankSendAndDirectorActivityRules() {
        assertEquals(ComposerAction.FUNCTIONS, UiLogic.composerAction("", directorActive = false))
        assertEquals(ComposerAction.FUNCTIONS, UiLogic.composerAction("   ", directorActive = false))
        assertEquals(ComposerAction.SEND, UiLogic.composerAction("hello", directorActive = false))
        assertEquals(ComposerAction.STOP, UiLogic.composerAction("", directorActive = true))
        assertEquals(ComposerAction.STOP, UiLogic.composerAction("typed while active", directorActive = true))
        // A queued trigger with no in-flight model call still keeps STOP and blocks new sends.
        assertTrue(DirectorState(running = false, pendingTriggers = 1).active)
        assertTrue(DirectorState(running = true, pendingTriggers = 0).active)
        assertFalse(DirectorState(running = false, pendingTriggers = 0).active)
    }

    @Test
    fun functionSheetHasExactlyThreeCraftFeaturesAndBadgeOnlyWhenRunningTasksExist() {
        assertEquals(
            listOf(FunctionItem.TASKS, FunctionItem.DOCUMENTS, FunctionItem.SETTINGS),
            UiLogic.functionItems,
        )
        assertEquals(3, UiLogic.functionItems.size)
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
            AppRoute.Documents,
            AppRoute.DocumentPreview("d1"),
            AppRoute.DocumentEditor(null),
            AppRoute.DocumentEditor("d1"),
            AppRoute.Settings,
            AppRoute.LargeModels,
            AppRoute.Agent,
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
        assertEquals(AppRoute.Documents, RouteCodec.parent(AppRoute.DocumentPreview("d1")))
        assertEquals(AppRoute.DocumentPreview("d1"), RouteCodec.parent(AppRoute.DocumentEditor("d1")))
        assertEquals(AppRoute.Documents, RouteCodec.parent(AppRoute.DocumentEditor(null)))
        assertEquals(AppRoute.Chat, RouteCodec.parent(AppRoute.Settings))
        assertEquals(AppRoute.Settings, RouteCodec.parent(AppRoute.LargeModels))
        assertEquals(AppRoute.Settings, RouteCodec.parent(AppRoute.Agent))
        assertEquals(AppRoute.Agent, RouteCodec.parent(AppRoute.ChildAgents))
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
