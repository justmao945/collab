package app.collab

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class StreamPacingTest {
    @Test
    fun burstRevealsInSteadyBoundedStepsInsteadOfOneJump() {
        var position = 0f
        val target = 240
        val first = StreamPacing.advance(position, target, elapsedMs = 16L)
        assertTrue("first frame must reveal something", first > 0f)
        assertTrue("a burst must not appear in one frame", first < target.toFloat() * 0.25f)

        val steps = mutableListOf<Float>()
        repeat(10) {
            position = StreamPacing.advance(position, target, elapsedMs = 16L)
            steps += position
        }
        assertTrue("reveal must advance monotonically", steps.zipWithNext().all { (a, b) -> b > a })
        assertTrue("every frame stays incremental", steps.first() < 30f)
    }

    @Test
    fun catchesUpWithoutExceedingTargetAndSnapsOnShorterTarget() {
        var position = 0f
        repeat(400) {
            position = StreamPacing.advance(position, targetLength = 120, elapsedMs = 16L)
        }
        assertEquals(120f, position, 0.001f)

        // A new shorter round resets cleanly instead of retaining extra characters.
        val reset = StreamPacing.advance(position, targetLength = 30, elapsedMs = 16L)
        assertEquals(30f, reset, 0.001f)
        assertEquals(0f, StreamPacing.advance(position, targetLength = 0, elapsedMs = 16L), 0.001f)
    }

    @Test
    fun longFrameGapsAreClampedSoPausingDoesNotJump() {
        val afterPause = StreamPacing.advance(0f, targetLength = 500, elapsedMs = 5_000L)
        assertTrue("a paused frame must stay bounded", afterPause <= 75f)
    }
}
