package app.collab

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The stick-to-bottom decision is anchored on the last item's pixel position. These tests pin the
 * cases the old item-count heuristics got wrong: a tall final item the user is reading, a short
 * list that cannot scroll, and streaming growth at the viewport edge.
 */
class TimelineFollowTest {
    private val threshold = 48

    @Test
    fun settledAtTheEndOfTheListCountsAsNearBottom() {
        // At rest the only gap is the 12 dp trailing content padding.
        assertTrue(
            TimelineFollow.isNearBottom(
                lastVisibleIndex = 9,
                lastItemIndex = 9,
                bottomGapPx = 12,
                canScrollForward = false,
                thresholdPx = threshold,
            ),
        )
        // Streaming just grew the last row: the end sits inside the threshold band.
        assertTrue(
            TimelineFollow.isNearBottom(
                lastVisibleIndex = 9,
                lastItemIndex = 9,
                bottomGapPx = -30,
                canScrollForward = true,
                thresholdPx = threshold,
            ),
        )
    }

    @Test
    fun readingInsideATallLastItemIsNotNearBottom() {
        // Same last index, but the end of the item is far below the viewport.
        assertFalse(
            TimelineFollow.isNearBottom(
                lastVisibleIndex = 9,
                lastItemIndex = 9,
                bottomGapPx = -400,
                canScrollForward = true,
                thresholdPx = threshold,
            ),
        )
    }

    @Test
    fun scrolledAwayFromTheEndIsNotNearBottomEvenWhenTheLastVisibleItemFillsTheViewport() {
        assertFalse(
            TimelineFollow.isNearBottom(
                lastVisibleIndex = 3,
                lastItemIndex = 9,
                bottomGapPx = 0,
                canScrollForward = true,
                thresholdPx = threshold,
            ),
        )
    }

    @Test
    fun shortListEmptyListAndUnknownViewportCannotBeAwayFromTheEnd() {
        assertTrue(
            TimelineFollow.isNearBottom(
                lastVisibleIndex = 1,
                lastItemIndex = 1,
                bottomGapPx = 900,
                canScrollForward = false,
                thresholdPx = threshold,
            ),
        )
        assertTrue(
            TimelineFollow.isNearBottom(
                lastVisibleIndex = null,
                lastItemIndex = -1,
                bottomGapPx = 0,
                canScrollForward = false,
                thresholdPx = threshold,
            ),
        )
        assertFalse(
            TimelineFollow.isNearBottom(
                lastVisibleIndex = null,
                lastItemIndex = 4,
                bottomGapPx = 0,
                canScrollForward = true,
                thresholdPx = threshold,
            ),
        )
    }

    @Test
    fun userDragAwayFromBottomReleasesEvenInsideThreshold() {
        // At the bottom a small upward drag moves the end down slightly but stays within 48 px.
        assertFalse(
            TimelineFollow.followingAfterSettle(
                following = true,
                userScrolled = true,
                dragStartBottomGapPx = 20,
                lastVisibleIndex = 9,
                lastItemIndex = 9,
                bottomGapPx = 10,
                canScrollForward = true,
                thresholdPx = threshold,
            ),
        )
    }

    @Test
    fun dragBackTowardBottomWithinThresholdRelatches() {
        assertTrue(
            TimelineFollow.followingAfterSettle(
                following = false,
                userScrolled = true,
                dragStartBottomGapPx = 10,
                lastVisibleIndex = 9,
                lastItemIndex = 9,
                bottomGapPx = 20,
                canScrollForward = true,
                thresholdPx = threshold,
            ),
        )
        // Ending exactly at the end always latches, even without a gap delta.
        assertTrue(
            TimelineFollow.followingAfterSettle(
                following = false,
                userScrolled = true,
                dragStartBottomGapPx = 12,
                lastVisibleIndex = 9,
                lastItemIndex = 9,
                bottomGapPx = 12,
                canScrollForward = false,
                thresholdPx = threshold,
            ),
        )
    }

    @Test
    fun overscrollAtTheEndStaysLatched() {
        assertTrue(
            TimelineFollow.followingAfterSettle(
                following = true,
                userScrolled = true,
                dragStartBottomGapPx = 12,
                lastVisibleIndex = 9,
                lastItemIndex = 9,
                bottomGapPx = -20,
                canScrollForward = false,
                thresholdPx = threshold,
            ),
        )
    }

    @Test
    fun layoutGrowthWithoutUserScrollKeepsPreviousLatch() {
        assertTrue(
            TimelineFollow.followingAfterSettle(
                following = true,
                userScrolled = false,
                dragStartBottomGapPx = null,
                lastVisibleIndex = 9,
                lastItemIndex = 9,
                bottomGapPx = -30,
                canScrollForward = true,
                thresholdPx = threshold,
            ),
        )
        assertFalse(
            TimelineFollow.followingAfterSettle(
                following = false,
                userScrolled = false,
                dragStartBottomGapPx = null,
                lastVisibleIndex = 9,
                lastItemIndex = 9,
                bottomGapPx = 0,
                canScrollForward = false,
                thresholdPx = threshold,
            ),
        )
    }

    @Test
    fun scrollDeltaPinsTheEndOfTheLastItemAboveTheTrailingPadding() {
        // Already resting at the end: no scroll.
        assertEquals(
            0,
            TimelineFollow.scrollToBottomDeltaPx(
                lastVisibleIndex = 9,
                lastItemIndex = 9,
                bottomGapPx = 12,
                afterContentPaddingPx = 12,
            ),
        )
        // One new streamed line (~22 dp) pushed the end below the viewport.
        assertEquals(
            34,
            TimelineFollow.scrollToBottomDeltaPx(
                lastVisibleIndex = 9,
                lastItemIndex = 9,
                bottomGapPx = -22,
                afterContentPaddingPx = 12,
            ),
        )
        // Content shorter than the viewport never scrolls backwards.
        assertEquals(
            0,
            TimelineFollow.scrollToBottomDeltaPx(
                lastVisibleIndex = 1,
                lastItemIndex = 1,
                bottomGapPx = 600,
                afterContentPaddingPx = 12,
            ),
        )
        // The last item is not on screen: the caller jumps to the last index first.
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
