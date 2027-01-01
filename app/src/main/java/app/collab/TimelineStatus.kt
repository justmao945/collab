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
