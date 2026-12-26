package app.collab

/**
 * Pure stick-to-bottom rules for the chat timeline. Kept free of Compose types so the follow
 * contract is unit-testable on the JVM.
 *
 * Following is anchored on the last item's pixel position in the viewport, never on an item
 * count: with 20 dp rows a count-based guess yanks a reader who sits inside a tall final item.
 */
object TimelineFollow {
    /** Distance from the timeline end, in dp, that still counts as "reading the latest". */
    const val BOTTOM_THRESHOLD_DP = 48

    /**
     * True when the timeline is visually anchored at its end.
     *
     * [bottomGapPx] is `viewportEndOffset - (lastVisibleItem.offset + lastVisibleItem.size)`.
     * It is the trailing content padding at rest, negative while the end of the final item is
     * below the viewport (streaming growth or a tall answer being read), and larger than the
     * threshold when the content is shorter than the viewport. `canScrollForward == false`
     * means the list cannot leave the end, so the reader is at the bottom by definition.
     */
    fun isNearBottom(
        lastVisibleIndex: Int?,
        lastItemIndex: Int,
        bottomGapPx: Int,
        canScrollForward: Boolean,
        thresholdPx: Int,
    ): Boolean {
        if (lastItemIndex < 0) return true
        if (!canScrollForward) return true
        if (lastVisibleIndex == null) return false
        if (lastVisibleIndex != lastItemIndex) return false
        return kotlin.math.abs(bottomGapPx) <= thresholdPx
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
