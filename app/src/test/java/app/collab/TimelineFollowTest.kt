package app.collab

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * Pure follow/chip rules. These pin the cases item-count heuristics got wrong: reading inside a
 * tall final item, streaming growth at the viewport edge, and one-gesture return to the bottom.
 */
class TimelineFollowTest {
    @Test
    fun userMovementAwayFromTheEndEntersScrolledUp() {
        assertEquals(
            TimelineChipState.ScrolledUp,
            TimelineFollow.chipStateForViewport(
                current = TimelineChipState.AtBottom,
                lastVisibleIndex = 9,
                lastItemIndex = 9,
                canScrollForward = true,
                scrolledTowardOlder = true,
                userScrolling = true,
            ),
        )
        // A small drag that just leaves the end (still last item visible) must detach too.
        assertEquals(
            TimelineChipState.ScrolledUp,
            TimelineFollow.chipStateForViewport(
                current = TimelineChipState.AtBottom,
                lastVisibleIndex = 9,
                lastItemIndex = 9,
                canScrollForward = true,
                scrolledTowardOlder = false,
                userScrolling = true,
            ),
        )
    }

    @Test
    fun layoutGrowthAndStreamingPinsKeepChipHidden() {
        // A new row or streamed growth shifts layout while the list stays latched: no user
        // scrolling and no older movement must never show the chip.
        assertEquals(
            TimelineChipState.AtBottom,
            TimelineFollow.chipStateForViewport(
                current = TimelineChipState.AtBottom,
                lastVisibleIndex = 8,
                lastItemIndex = 9,
                canScrollForward = true,
                scrolledTowardOlder = false,
                userScrolling = false,
            ),
        )
        // Dragging toward newer content while already at the exact end keeps following armed.
        assertEquals(
            TimelineChipState.AtBottom,
            TimelineFollow.chipStateForViewport(
                current = TimelineChipState.AtBottom,
                lastVisibleIndex = 9,
                lastItemIndex = 9,
                canScrollForward = false,
                scrolledTowardOlder = false,
                userScrolling = true,
            ),
        )
    }

    @Test
    fun scrolledUpOnlyReturnsToAtBottomAtTheExactEnd() {
        // Flinging while reading history keeps the chip visible.
        assertEquals(
            TimelineChipState.ScrolledUp,
            TimelineFollow.chipStateForViewport(
                current = TimelineChipState.ScrolledUp,
                lastVisibleIndex = 8,
                lastItemIndex = 9,
                canScrollForward = true,
                scrolledTowardOlder = false,
                userScrolling = true,
            ),
        )
        // A new row arrives while scrolled up: chip stays visible, no auto-follow.
        assertEquals(
            TimelineChipState.ScrolledUp,
            TimelineFollow.chipStateForViewport(
                current = TimelineChipState.ScrolledUp,
                lastVisibleIndex = 8,
                lastItemIndex = 10,
                canScrollForward = true,
                scrolledTowardOlder = false,
                userScrolling = false,
            ),
        )
        // A tall final item whose top is visible but whose end is far below is not the bottom.
        assertEquals(
            TimelineChipState.ScrolledUp,
            TimelineFollow.chipStateForViewport(
                current = TimelineChipState.ScrolledUp,
                lastVisibleIndex = 9,
                lastItemIndex = 9,
                canScrollForward = true,
                scrolledTowardOlder = false,
                userScrolling = true,
            ),
        )
        // Hovering near the end without actually reaching it must not hide the chip.
        assertEquals(
            TimelineChipState.ScrolledUp,
            TimelineFollow.chipStateForViewport(
                current = TimelineChipState.ScrolledUp,
                lastVisibleIndex = 9,
                lastItemIndex = 9,
                canScrollForward = true,
                scrolledTowardOlder = false,
                userScrolling = false,
            ),
        )
        // Actually reaching the end flips back immediately, even before a fling settles.
        assertEquals(
            TimelineChipState.AtBottom,
            TimelineFollow.chipStateForViewport(
                current = TimelineChipState.ScrolledUp,
                lastVisibleIndex = 9,
                lastItemIndex = 9,
                canScrollForward = false,
                scrolledTowardOlder = false,
                userScrolling = true,
            ),
        )
        // Moving back toward older while near the end does not flip to AtBottom.
        assertEquals(
            TimelineChipState.ScrolledUp,
            TimelineFollow.chipStateForViewport(
                current = TimelineChipState.ScrolledUp,
                lastVisibleIndex = 9,
                lastItemIndex = 9,
                canScrollForward = false,
                scrolledTowardOlder = true,
                userScrolling = true,
            ),
        )
    }

    @Test
    fun scrollDeltaPinsTheEndOfTheLastItemAboveTheTrailingPadding() {
        assertEquals(
            0,
            TimelineFollow.scrollToBottomDeltaPx(
                lastVisibleIndex = 9,
                lastItemIndex = 9,
                bottomGapPx = 12,
                afterContentPaddingPx = 12,
            ),
        )
        assertEquals(
            34,
            TimelineFollow.scrollToBottomDeltaPx(
                lastVisibleIndex = 9,
                lastItemIndex = 9,
                bottomGapPx = -22,
                afterContentPaddingPx = 12,
            ),
        )
        assertEquals(
            0,
            TimelineFollow.scrollToBottomDeltaPx(
                lastVisibleIndex = 1,
                lastItemIndex = 1,
                bottomGapPx = 600,
                afterContentPaddingPx = 12,
            ),
        )
        assertNull(
            TimelineFollow.scrollToBottomDeltaPx(
                lastVisibleIndex = 2,
                lastItemIndex = 9,
                bottomGapPx = 0,
                afterContentPaddingPx = 12,
            ),
        )
        assertEquals(
            0,
            TimelineFollow.scrollToBottomDeltaPx(
                lastVisibleIndex = null,
                lastItemIndex = -1,
                bottomGapPx = 0,
                afterContentPaddingPx = 12,
            ),
        )
    }
}
