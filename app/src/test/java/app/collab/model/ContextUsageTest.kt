package app.collab.model

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ContextUsageTest {
    @Test
    fun displayUsesRealPromptTokensAgainstTriggerAndClampsTo100() {
        assertNull(ContextUsage.display(null, 1_000))
        assertNull(ContextUsage.display(100, 0))
        assertNull(ContextUsage.display(100, -1))

        val half = ContextUsage.display(500, 1_000)!!
        assertEquals(50, half.percent)
        assertEquals(500L, half.usedTokens)
        assertEquals(1_000L, half.limitTokens)
        assertEquals(100, ContextUsage.display(1_000, 1_000)!!.percent)
        assertEquals(100, ContextUsage.display(9_999, 1_000)!!.percent)
        assertEquals(0, ContextUsage.display(0, 1_000)!!.percent)
        assertEquals(0, ContextUsage.display(-50, 1_000)!!.percent)
        assertEquals(33, ContextUsage.display(1, 3)!!.percent)
    }

    @Test
    fun ringVisibilityIsHonestWithoutUsage() {
        assertFalse(ContextUsage.showRing(null, directorActive = false))
        assertTrue(ContextUsage.showRing(null, directorActive = true))
        assertTrue(ContextUsage.showRing(0, directorActive = false))
        assertTrue(ContextUsage.showRing(500, directorActive = false))
        assertTrue(ContextUsage.indeterminate(null, directorActive = true))
        assertFalse(ContextUsage.indeterminate(0, directorActive = true))
        assertFalse(ContextUsage.indeterminate(null, directorActive = false))
    }
}
