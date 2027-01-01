package app.collab

/** Stable visibility state of the "↓ Latest" jump chip. */
enum class TimelineChipState { AtBottom, ScrolledUp }

/**
 * Pure stick-to-bottom and jump-chip rules for the chat timeline. Kept free of Compose types so
 * the follow contract is unit-testable on the JVM.
 */
object TimelineFollow {
    /**
     * State machine for the jump chip. [TimelineChipState.ScrolledUp] is only entered while the
     * user scrolls away from the exact end, and it is only left once the viewport reaches that
     * exact end again: a small pull never re-latches by proximity, and a fling that overshoots
     * the end cannot flicker the chip back on. Layout growth and programmatic pinning (no user
     * scroll) never change the state.
     */
    fun chipStateForViewport(
        current: TimelineChipState,
        lastVisibleIndex: Int?,
        lastItemIndex: Int,
        canScrollForward: Boolean,
        scrolledTowardOlder: Boolean,
        userScrolling: Boolean,
    ): TimelineChipState {
        if (lastItemIndex < 0) return TimelineChipState.AtBottom
        val atExactEnd = lastVisibleIndex == lastItemIndex && !canScrollForward
        return when (current) {
            TimelineChipState.AtBottom -> {
                val leftBottom = scrolledTowardOlder || (userScrolling && !atExactEnd)
                if (leftBottom) TimelineChipState.ScrolledUp else TimelineChipState.AtBottom
            }

            TimelineChipState.ScrolledUp -> {
                if (atExactEnd && !scrolledTowardOlder) {
                    TimelineChipState.AtBottom
                } else {
                    TimelineChipState.ScrolledUp
                }
            }
        }
    }

    /**
     * Pixels to scroll forward so the end of the last item and its trailing content padding are
     * visible again, or 0 when they already are. Returns null when the last item is not on screen
     * at all, in which case the caller jumps to the last index first.
     */
    fun scrollToBottomDeltaPx(
        lastVisibleIndex: Int?,
        lastItemIndex: Int,
        bottomGapPx: Int,
        afterContentPaddingPx: Int,
    ): Int? {
        if (lastItemIndex < 0) return 0
        if (lastVisibleIndex == null || lastVisibleIndex != lastItemIndex) return null
        return (afterContentPaddingPx - bottomGapPx).coerceAtLeast(0)
    }
}
