package app.collab.director

import app.collab.model.ModelDelta
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class StreamTokenSpeedTest {
    @Test
    fun reasoningContributesToTokenUnitsWithoutEnteringVisibleText() {
        val buffer = StreamBuffer()
        buffer.append(ModelDelta(reasoning = "思考思考")) // 4 CJK chars * 3 units = 12
        buffer.append(ModelDelta(content = "abcd")) // 4 ASCII chars * 1 unit = 4

        val units = buffer.drainTokens()
        assertEquals(16L, units)
        // 16 weighted units / 4 units per token = 4 estimated tokens.
        assertEquals(4, (units / 4.0).toInt())

        val visible = buffer.drain()
        assertEquals("abcd", visible)
        assertFalse(visible.contains("思考"))
        assertEquals(0L, buffer.drainTokens())
    }

    @Test
    fun clearedActivityResetsStatusFieldsAndActiveFlagComesFromRunningOrPending() {
        val running = DirectorState(
            running = true,
            pendingTriggers = 2,
            phase = DirectorPhase.TOOL_CALLING,
            activeToolName = "task",
            activeToolIndex = 2,
            activeToolCount = 3,
            tokensPerSecond = 41,
        )
        assertTrue(running.active)
        val idle = running.clearedActivity(running = false)
        assertEquals(DirectorPhase.THINKING, idle.phase)
        assertEquals(null, idle.activeToolName)
        assertEquals(0, idle.tokensPerSecond)
        assertEquals(0L, idle.phaseStartedAt)
        assertEquals(2, idle.pendingTriggers)
        assertTrue("pending triggers keep director active until consumed", idle.active)
    }
}
