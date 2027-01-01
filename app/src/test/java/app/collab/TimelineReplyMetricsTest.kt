package app.collab

import app.collab.db.TimelineMessageEntity
import app.collab.net.NodeJson
import app.collab.provider.ReplyMetrics
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class TimelineReplyMetricsTest {
    private val metrics = ReplyMetrics(
        durationMs = 3_400L,
        promptTokens = 1_000L,
        cachedTokens = 400L,
        completionTokens = 100L,
        costs = mapOf("CNY" to 0.01512),
    )

    @Test
    fun decodesStoredReplyMetrics() {
        val entity = TimelineMessageEntity(
            id = "assistant:p:0",
            role = "assistant",
            content = "answer",
            createdAt = 10L,
            replyMetrics = NodeJson.encodeToString(ReplyMetrics.serializer(), metrics),
        )

        val item = UiLogic.timelineItemOf(entity)

        assertEquals(metrics, item.replyMetrics)
    }

    @Test
    fun malformedStoredReplyMetricsAreIgnored() {
        val entity = TimelineMessageEntity(
            id = "assistant:p:0",
            role = "assistant",
            content = "answer",
            createdAt = 10L,
            replyMetrics = "{not-json",
        )

        assertNull(UiLogic.timelineItemOf(entity).replyMetrics)
    }
}
