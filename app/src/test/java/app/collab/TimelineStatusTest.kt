package app.collab

import app.collab.director.DirectorPhase
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** Truth table for when the trailing streaming status line is shown. */
class TimelineStatusTest {
    @Test
    fun noPhaseNeverShowsStatus() {
        assertFalse(showsStatusBar(null, hasBody = false))
        assertFalse(showsStatusBar(null, hasBody = true))
    }

    @Test
    fun thinkingAlwaysShowsStatus() {
        assertTrue(showsStatusBar(DirectorPhase.THINKING, hasBody = false))
        assertTrue(showsStatusBar(DirectorPhase.THINKING, hasBody = true))
    }

    @Test
    fun respondingWithoutBodyShowsStatus() {
        assertTrue(showsStatusBar(DirectorPhase.RESPONDING, hasBody = false))
    }

    @Test
    fun respondingWithBodyHidesStatus() {
        assertFalse(showsStatusBar(DirectorPhase.RESPONDING, hasBody = true))
    }

    @Test
    fun toolCallingWithoutBodyShowsStatus() {
        assertTrue(showsStatusBar(DirectorPhase.TOOL_CALLING, hasBody = false))
    }

    @Test
    fun toolCallingWithBodyShowsStatus() {
        assertTrue(showsStatusBar(DirectorPhase.TOOL_CALLING, hasBody = true))
    }
}
