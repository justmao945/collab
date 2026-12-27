package app.collab

/**
 * Character-level reveal pacing for streamed assistant text. Network deltas can arrive in bursts;
 * revealing new text at a bounded, frame-by-frame rate keeps the visible flow continuous while a
 * proportional term catches up with the latest target quickly.
 */
object StreamPacing {
    /** Steady reveal speed even when only a few characters are pending. */
    const val BASE_CHARS_PER_SECOND = 42f

    /** Additional speed per pending character; catches up without a visible jump. */
    const val CATCH_UP_PER_SECOND = 9f

    /** Upper bound so a large burst still flows instead of appearing all at once. */
    const val MAX_CHARS_PER_SECOND = 720f

    /** Frame gaps longer than this (pause/GC) must not turn into a visible jump. */
    const val MAX_FRAME_MS = 100L

    fun advance(current: Float, targetLength: Int, elapsedMs: Long): Float {
        if (targetLength <= 0) return 0f
        val boundedCurrent = current.coerceIn(0f, targetLength.toFloat())
        if (boundedCurrent >= targetLength) return targetLength.toFloat()
        val dt = elapsedMs.coerceIn(0L, MAX_FRAME_MS) / 1000f
        if (dt <= 0f) return boundedCurrent
        val pending = targetLength - boundedCurrent
        val speed = (BASE_CHARS_PER_SECOND + pending * CATCH_UP_PER_SECOND)
            .coerceAtMost(MAX_CHARS_PER_SECOND)
        return (boundedCurrent + speed * dt).coerceAtMost(targetLength.toFloat())
    }
}
