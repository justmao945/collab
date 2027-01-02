package app.collab

import app.collab.db.TimelineMessageEntity
import app.collab.director.DirectorActivityInfo
import app.collab.director.DirectorPhase
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

/** Chronological ordering across messages, task cards, completion events and live rows. */
class TimelineOrderTest {
    private fun message(
        id: String,
        role: String,
        createdAt: Long,
        status: String = "complete",
        content: String = id,
    ) = TimelineMessageEntity(
        id = id,
        role = role,
        kind = if (role == "task") "task" else "chat",
        content = content,
        createdAt = createdAt,
        status = status,
        refId = if (role == "task") id.removePrefix("worker:") else null,
    )

    @Test
    fun liveAssistantRowIsInsertedAtItsRoundStartInsteadOfAfterNewerRows() {
        val prompt = message("p1", "user", 1_000L)
        val toolRoundReply = message("assistant:p1:0", "assistant", 1_100L)
        val card = message("worker:w1", "task", 1_150L)
        val followUp = message("p2", "user", 1_500L)
        val info = DirectorActivityInfo(phaseStartedAt = 1_200L, tokensPerSecond = 32)

        val merged = UiLogic.mergeTimeline(
            // Deliberately unsorted input; every chat row must still render by createdAt.
            messages = listOf(followUp, card, prompt, toolRoundReply),
            streamingText = "接着处理中",
            directorActive = true,
            directorPhase = DirectorPhase.THINKING,
            activeAssistantId = "assistant:p1:1",
            activeCreatedAt = 1_200L,
            activityInfo = info,
        )

        assertEquals(
            listOf("p1", "assistant:p1:0", "worker:w1", "assistant:p1:1", "p2"),
            merged.map { it.id },
        )
        assertEquals(info, merged[3].activityInfo)
        assertEquals(DirectorPhase.THINKING, merged[3].activePhase)
        assertTrue(merged.allIndexedSorted())
    }

    @Test
    fun persistedActiveRowKeepsPositionAndOnlyActiveRowGetsLiveStatus() {
        val prompt = message("p1", "user", 100L)
        val persisted = message("assistant:p1:0", "assistant", 110L, status = "streaming")
        val laterCard = message("worker:w1", "task", 120L)
        val base = UiLogic.mergeTimeline(
            messages = listOf(prompt, persisted, laterCard),
            streamingText = "",
        )

        val active = UiLogic.mergeStreamingTimeline(
            base = base,
            streamingText = "hello",
            directorActive = true,
            directorPhase = DirectorPhase.TOOL_CALLING,
            activeAssistantId = "assistant:p1:0",
            activityInfo = DirectorActivityInfo(toolName = "task", toolIndex = 1, toolCount = 2),
        )
        assertEquals("assistant:p1:0", active[1].id)
        assertEquals("task", active[1].activityInfo?.toolName)
        assertNull(active[2].activityInfo)
        assertSame("unchanged task card identity is reused", base[2], active[2])
    }

    private fun List<TimelineItem>.allIndexedSorted(): Boolean =
        zipWithNext().all { (a, b) -> a.createdAt <= b.createdAt }
}
