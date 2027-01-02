package app.collab.ui

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class StreamingRevealTest {
    @Test
    fun burstRevealsProgressivelyWithoutDumpingWholeChunk() {
        val text = "abcdefghijklmnopqrstuvwxyz".repeat(4) // 104 chars delivered in one burst
        var revealed = 0
        val first = nextStreamingRevealLength(text, revealed, dtMs = 24)
        assertTrue("first frame must not dump the whole burst: $first", first in 1 until 20)

        var ticks = 0
        var prev = revealed
        while (revealed < text.length && ticks < 60) {
            revealed = nextStreamingRevealLength(text, revealed, dtMs = 24)
            assertTrue("reveal is strictly monotonic", revealed > prev)
            prev = revealed
            ticks++
        }
        assertEquals("burst drains promptly to full length", text.length, revealed)
        assertTrue("burst spread over multiple frames, ticks=$ticks", ticks in 8..45)
    }

    @Test
    fun neverSplitsSurrogatePairsAndHandlesZeroDt() {
        val text = "ab😀cd🚀ef"
        var pos = 0
        repeat(20) {
            val next = nextStreamingRevealLength(text, pos, dtMs = 8)
            if (next < text.length) {
                assertTrue("cut must not sit between surrogate halves", !Character.isHighSurrogate(text[next - 1]))
            }
            pos = next
        }
        assertEquals(text.length, pos)
        val tinyDt = nextStreamingRevealLength("abcd", 0, dtMs = 0)
        assertTrue("clamped tiny dt still advances by a small step: $tinyDt", tinyDt in 1..2)
    }
}
