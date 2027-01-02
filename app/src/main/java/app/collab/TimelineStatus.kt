package app.collab

import app.collab.director.DirectorPhase

/**
 * Visibility rule for the trailing streaming status line ("Thinking… / Calling tools… /
 * Replying…"). Kept free of Compose types so it is unit-testable on the JVM.
 *
 * [DirectorPhase.RESPONDING] only needs the line while no answer text exists yet; once text is
 * streaming it is its own progress signal. Thinking and tool calling always show it.
 */
fun showsStatusBar(phase: DirectorPhase?, hasBody: Boolean): Boolean =
    phase != null && (phase != DirectorPhase.RESPONDING || !hasBody)

/** Optional `name (i/n)` label for the currently executing tool in a sequential batch. */
fun formatToolActivityLabel(name: String?, index: Int, count: Int): String? {
    if (name.isNullOrBlank()) return null
    return if (count > 1 && index in 1..count) "$name ($index/$count)" else name
}

/** Pure status-line assembly: thinking adds tok/s, tool calling adds tool name and elapsed time. */
fun formatDirectorStatus(
    phase: DirectorPhase?,
    label: String,
    elapsedText: String,
    speedText: String,
    toolLabel: String?,
): String = when (phase) {
    DirectorPhase.THINKING -> listOf(label, elapsedText, speedText).joinToString(" · ")
    DirectorPhase.TOOL_CALLING -> listOfNotNull(label, toolLabel, elapsedText).joinToString(" · ")
    else -> listOf(label, elapsedText).joinToString(" · ")
}
