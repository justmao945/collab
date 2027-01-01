package app.collab.ui

import android.os.Handler
import android.os.Looper
import androidx.compose.foundation.gestures.scrollBy
import androidx.compose.foundation.interaction.DragInteraction
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.MutableState
import androidx.compose.runtime.State
import androidx.compose.runtime.getValue
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.saveable.Saver
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import app.collab.TimelineChipState
import app.collab.TimelineFollow
import app.collab.TimelineItem
import kotlin.coroutines.resume
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine

internal val FollowStateSaver = Saver<TimelineChipState, Boolean>(
    save = { it == TimelineChipState.AtBottom },
    restore = { if (it) TimelineChipState.AtBottom else TimelineChipState.ScrolledUp },
)

/** Snapshot of what the auto-follow decision needs from one timeline layout pass. */
internal data class FollowFrame(
    val firstVisibleIndex: Int?,
    val firstVisibleOffset: Int,
    val lastItemIndex: Int,
    val lastVisibleIndex: Int?,
    val bottomGapPx: Int,
    val afterContentPaddingPx: Int,
    val canScrollForward: Boolean,
    val timelineSize: Int,
    val lastContentLength: Int,
    val userScrolling: Boolean,
    val scrolling: Boolean,
)

/**
 * Stable follow/chip state machine. Only user movement toward older rows flips the chip to
 * ScrolledUp; reaching the bottom flips back immediately so one pull hides it. While AtBottom,
 * new rows animate in (one row) or jump (bulk), and streaming growth pins the end.
 */
@Composable
internal fun TimelineFollowEffect(
    listState: LazyListState,
    latestTimeline: State<List<TimelineItem>>,
    chipState: TimelineChipState,
    onChipStateChange: (TimelineChipState) -> Unit,
    userScrollActive: MutableState<Boolean>,
) {
    val latestChipState = rememberUpdatedState(chipState)
    val latestChipChange = rememberUpdatedState(onChipStateChange)
    LaunchedEffect(listState) {
        var lastFirstIndex: Int? = null
        var lastFirstOffset = 0
        var lastItemCount = -1
        var initialPositionPending = true
        var dragPending = false
        val mainHandler = Handler(Looper.getMainLooper())
        suspend fun afterLayout() = suspendCancellableCoroutine<Unit> { cont ->
            mainHandler.post { if (cont.isActive) cont.resume(Unit) }
        }
        coroutineScope {
            launch {
                listState.interactionSource.interactions.collect { interaction ->
                    when (interaction) {
                        is DragInteraction.Start -> {
                            dragPending = true
                            userScrollActive.value = true
                        }

                        is DragInteraction.Stop, is DragInteraction.Cancel -> {
                            dragPending = false
                            if (!listState.isScrollInProgress) userScrollActive.value = false
                        }
                    }
                }
            }
            launch {
                snapshotFlow { listState.isScrollInProgress }
                    .distinctUntilChanged()
                    .collect { scrolling ->
                        if (!scrolling) {
                            dragPending = false
                            userScrollActive.value = false
                        } else if (dragPending) {
                            userScrollActive.value = true
                        }
                    }
            }
            snapshotFlow {
                val info = listState.layoutInfo
                val first = info.visibleItemsInfo.firstOrNull()
                val last = info.visibleItemsInfo.lastOrNull()
                val items = latestTimeline.value
                FollowFrame(
                    firstVisibleIndex = first?.index,
                    firstVisibleOffset = first?.offset ?: 0,
                    lastItemIndex = info.totalItemsCount - 1,
                    lastVisibleIndex = last?.index,
                    bottomGapPx = last?.let {
                        info.viewportEndOffset - (it.offset + it.size)
                    } ?: 0,
                    afterContentPaddingPx = info.afterContentPadding,
                    canScrollForward = listState.canScrollForward,
                    timelineSize = items.size,
                    lastContentLength = items.lastOrNull()?.content?.length ?: 0,
                    userScrolling = userScrollActive.value,
                    scrolling = listState.isScrollInProgress,
                )
            }
                .distinctUntilChanged()
                .collect { frame ->
                    val firstIndex = frame.firstVisibleIndex
                    val previousFirstIndex = lastFirstIndex
                    val movedTowardOlder = frame.scrolling &&
                        firstIndex != null && previousFirstIndex != null &&
                        (
                            firstIndex < previousFirstIndex ||
                                (firstIndex == previousFirstIndex &&
                                    frame.firstVisibleOffset > lastFirstOffset)
                            )
                    lastFirstIndex = firstIndex
                    lastFirstOffset = frame.firstVisibleOffset
                    val previous = latestChipState.value
                    val next = TimelineFollow.chipStateForViewport(
                        current = previous,
                        lastVisibleIndex = frame.lastVisibleIndex,
                        lastItemIndex = frame.lastItemIndex,
                        canScrollForward = frame.canScrollForward,
                        scrolledTowardOlder = movedTowardOlder && frame.userScrolling,
                        userScrolling = frame.userScrolling,
                    )
                    if (next != previous) latestChipChange.value(next)
                    val itemDelta = frame.timelineSize - lastItemCount
                    lastItemCount = frame.timelineSize
                    if (next != TimelineChipState.AtBottom || frame.lastItemIndex < 0) {
                        if (frame.lastItemIndex >= 0) initialPositionPending = false
                        return@collect
                    }
                    if (initialPositionPending) {
                        initialPositionPending = false
                        val restored = frame.firstVisibleIndex != null &&
                            (frame.firstVisibleIndex > 0 || frame.firstVisibleOffset > 0)
                        if (restored) return@collect
                        val atEnd = frame.lastVisibleIndex == frame.lastItemIndex &&
                            frame.bottomGapPx <= frame.afterContentPaddingPx
                        if (!atEnd) listState.scrollToItem(frame.lastItemIndex)
                        return@collect
                    }
                    when {
                        itemDelta > 1 -> {
                            afterLayout()
                            listState.scrollToItem(frame.lastItemIndex)
                        }

                        itemDelta == 1 -> {
                            afterLayout()
                            listState.animateScrollToItem(frame.lastItemIndex)
                        }

                        !frame.scrolling -> {
                            val lastVisible = listState.layoutInfo.visibleItemsInfo.lastOrNull()
                            if (lastVisible == null || lastVisible.index != frame.lastItemIndex) {
                                afterLayout()
                                listState.scrollToItem(frame.lastItemIndex)
                            } else {
                                val delta = TimelineFollow.scrollToBottomDeltaPx(
                                    lastVisibleIndex = lastVisible.index,
                                    lastItemIndex = frame.lastItemIndex,
                                    bottomGapPx = frame.bottomGapPx,
                                    afterContentPaddingPx = frame.afterContentPaddingPx,
                                ) ?: 0
                                if (delta > 0) {
                                    afterLayout()
                                    listState.scrollBy(delta.toFloat())
                                }
                            }
                        }
                    }
                }
        }
    }
}
