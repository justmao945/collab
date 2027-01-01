package app.collab.ui

import app.collab.model.DEFAULT_THRESHOLD_PERCENT
import app.collab.model.NodeAgentDetail
import org.junit.Assert.assertEquals
import org.junit.Test

class ChildAgentThresholdTest {
    @Test
    fun thresholdComesFromNodeDetailAndClampsToTenThroughNinetyFive() {
        val detail = NodeAgentDetail(
            id = "small",
            executor = "builtin",
            contextWindow = 1_000_000,
            contextThresholdPercent = 62,
        )
        val percent = childAgentThresholdPercent(detail.contextThresholdPercent)
        assertEquals(62, percent)
        assertEquals(620_000L, childAgentTriggerTokens(detail.contextWindow, percent))
        assertEquals(10, childAgentThresholdPercent(3))
        assertEquals(95, childAgentThresholdPercent(99))
        assertEquals(100_000L, childAgentTriggerTokens(1_000_000, 5))
        assertEquals(950_000L, childAgentTriggerTokens(1_000_000, 120))
        assertEquals(50, childAgentThresholdPercent(null))
        assertEquals(DEFAULT_THRESHOLD_PERCENT, childAgentThresholdPercent(null))
        assertEquals(0L, childAgentTriggerTokens(-10, 50))
    }
}
