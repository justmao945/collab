package app.collab.ui

import kotlin.math.roundToInt

internal const val STREAM_REVEAL_TICK_MS = 24L
private const val STREAM_REVEAL_CATCHUP_MS = 160.0
private const val STREAM_MIN_CHARS_PER_MS = 0.055

/**
 * Advances a streaming text reveal by one frame step so bursty SSE chunks appear as a continuous
 * character stream. Never splits a UTF-16 surrogate pair and always terminates at [target].
 */
internal fun nextStreamingRevealLength(text: String, revealed: Int, dtMs: Long): Int {
    val target = text.length
    if (revealed >= target) return target
    val dt = dtMs.coerceIn(8L, 120L)
    val remaining = target - revealed
    val catchUp = (remaining * dt / STREAM_REVEAL_CATCHUP_MS).roundToInt()
    val floorStep = (dt * STREAM_MIN_CHARS_PER_MS).roundToInt().coerceAtLeast(1)
    val step = minOf(remaining, maxOf(catchUp, floorStep))
    var next = (revealed + step).coerceAtMost(target)
    if (next < target && next > 0 && Character.isHighSurrogate(text[next - 1])) next--
    if (next <= revealed) {
        next = (revealed + 1).coerceAtMost(target)
        if (next < target && next > 0 && Character.isHighSurrogate(text[next - 1])) {
            next = (next + 1).coerceAtMost(target)
        }
    }
    return next
}
