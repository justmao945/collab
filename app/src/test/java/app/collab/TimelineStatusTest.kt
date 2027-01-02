package app.collab

import androidx.compose.ui.unit.sp
import app.collab.director.DirectorPhase
import app.collab.ui.ASSISTANT_TEXT_FONT_SIZE
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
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

    @Test
    fun statusUsesSameFontSizeAsAssistantBody() {
        assertEquals(15.sp, ASSISTANT_TEXT_FONT_SIZE)
    }

    @Test
    fun statusTextIncludesElapsedSpeedAndToolDetails() {
        assertEquals(
            "思考中… · 4 秒 · 36 tok/s",
            formatDirectorStatus(
                phase = DirectorPhase.THINKING,
                label = "思考中…",
                elapsedText = "4 秒",
                speedText = "36 tok/s",
                toolLabel = null,
            ),
        )
        assertEquals(
            "调用工具… · task (1/3) · 2 秒",
            formatDirectorStatus(
                phase = DirectorPhase.TOOL_CALLING,
                label = "调用工具…",
                elapsedText = "2 秒",
                speedText = "0 tok/s",
                toolLabel = formatToolActivityLabel("task", index = 1, count = 3),
            ),
        )
        assertEquals(
            "Thinking… · 1s · 12 tok/s",
            formatDirectorStatus(
                phase = DirectorPhase.THINKING,
                label = "Thinking…",
                elapsedText = "1s",
                speedText = "12 tok/s",
                toolLabel = null,
            ),
        )
    }

    @Test
    fun toolLabelOmitsPositionForSingleCallAndBlankName() {
        assertEquals("web", formatToolActivityLabel("web", index = 1, count = 1))
        assertEquals("task (2/2)", formatToolActivityLabel("task", index = 2, count = 2))
        assertNull(formatToolActivityLabel("  ", index = 1, count = 2))
    }
}
