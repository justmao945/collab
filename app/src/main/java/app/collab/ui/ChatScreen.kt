package app.collab.ui

import androidx.activity.compose.BackHandler
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.scrollBy
import androidx.compose.foundation.interaction.DragInteraction
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.ime
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.union
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.Send
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import app.collab.AppRoute
import app.collab.CollabApplication
import app.collab.CollabUiState
import app.collab.CollabViewModel
import app.collab.FunctionItem
import app.collab.ProviderUsageState
import app.collab.R
import app.collab.StreamPacing
import app.collab.TimelineFollow
import app.collab.TimelineItem
import app.collab.UiLogic
import app.collab.data.ChatStore
import app.collab.director.DirectorPhase
import app.collab.model.WorkerDisplay
import app.collab.model.WorkerSummary
import app.collab.provider.ProviderCatalog
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

@Composable
fun ChatScreen(
    state: CollabUiState,
    viewModel: CollabViewModel,
    onComposerHeightChanged: (Int) -> Unit = {},
) {
    val container = (LocalContext.current.applicationContext as CollabApplication).container
    var showFunctions by rememberSaveable { mutableStateOf(false) }
    var showContextDetails by rememberSaveable { mutableStateOf(false) }
    var following by rememberSaveable { mutableStateOf(true) }
    val contextDismissDescription = stringResource(R.string.context_detail_dismiss)
    val listState = rememberLazyListState()
    val timeline = state.timeline
    val currentProviderId = state.agentSettings.model.providerId
    val openWorker: (String, String?) -> Unit = remember(viewModel) {
        { workerId, nodeId -> viewModel.navigate(AppRoute.WorkerDetail(workerId, nodeId)) }
    }
    var composerHeightPx by remember { mutableIntStateOf(0) }
    val density = LocalDensity.current
    val followThresholdPx = with(density) { TimelineFollow.BOTTOM_THRESHOLD_DP.dp.roundToPx() }
    val systemBottomInsetPx = WindowInsets.navigationBars.union(WindowInsets.ime).getBottom(density)
    val composerHeightDp = with(density) { composerHeightPx.toDp() }
    val bottomContentPadding = with(density) {
        (composerHeightPx + systemBottomInsetPx).toDp()
    } + 12.dp

    LaunchedEffect(showContextDetails, currentProviderId) {
        if (showContextDetails) viewModel.refreshProviderUsageIfStale(currentProviderId)
    }

    BackHandler(enabled = showFunctions || showContextDetails) {
        if (showContextDetails) {
            showContextDetails = false
        } else {
            showFunctions = false
        }
    }

    // Single stick-to-bottom mechanism for the timeline. Only user-driven settles change the
    // latch: streaming growth/new rows/IME insets keep it (following while latched, staying put
    // while released). A user drag away from the end releases even inside the threshold, while
    // dragging back toward the bottom within the threshold or reaching the exact end re-latches.
    LaunchedEffect(listState, followThresholdPx) {
        var wasScrolling = false
        var pendingUserDrag = false
        var dragStartGapPx: Int? = null
        fun currentBottomGapPx(): Int? {
            val info = listState.layoutInfo
            val lastVisible = info.visibleItemsInfo.lastOrNull() ?: return null
            return info.viewportEndOffset - (lastVisible.offset + lastVisible.size)
        }
        val interactionJob = launch {
            listState.interactionSource.interactions.collect { interaction ->
                when (interaction) {
                    is DragInteraction.Start -> {
                        pendingUserDrag = true
                        dragStartGapPx = currentBottomGapPx()
                    }
                    is DragInteraction.Stop, is DragInteraction.Cancel -> {
                        if (pendingUserDrag && !listState.isScrollInProgress) {
                            val info = listState.layoutInfo
                            val lastVisible = info.visibleItemsInfo.lastOrNull()
                            following = TimelineFollow.followingAfterSettle(
                                following = following,
                                userScrolled = true,
                                dragStartBottomGapPx = dragStartGapPx,
                                lastVisibleIndex = lastVisible?.index,
                                lastItemIndex = info.totalItemsCount - 1,
                                bottomGapPx = lastVisible?.let {
                                    info.viewportEndOffset - (it.offset + it.size)
                                } ?: 0,
                                canScrollForward = listState.canScrollForward,
                                thresholdPx = followThresholdPx,
                            )
                            pendingUserDrag = false
                            dragStartGapPx = null
                        }
                    }
                }
            }
        }
        try {
            snapshotFlow {
                val info = listState.layoutInfo
                val lastVisible = info.visibleItemsInfo.lastOrNull()
                FollowFrame(
                    lastItemIndex = info.totalItemsCount - 1,
                    lastVisibleIndex = lastVisible?.index,
                    bottomGapPx = lastVisible?.let {
                        info.viewportEndOffset - (it.offset + it.size)
                    } ?: 0,
                    afterContentPaddingPx = info.afterContentPadding,
                    canScrollForward = listState.canScrollForward,
                    scrolling = listState.isScrollInProgress,
                )
            }
                .distinctUntilChanged()
                .collect { frame ->
                    if (wasScrolling && !frame.scrolling && pendingUserDrag) {
                        following = TimelineFollow.followingAfterSettle(
                            following = following,
                            userScrolled = true,
                            dragStartBottomGapPx = dragStartGapPx,
                            lastVisibleIndex = frame.lastVisibleIndex,
                            lastItemIndex = frame.lastItemIndex,
                            bottomGapPx = frame.bottomGapPx,
                            canScrollForward = frame.canScrollForward,
                            thresholdPx = followThresholdPx,
                        )
                        pendingUserDrag = false
                        dragStartGapPx = null
                    }
                    if (following && !frame.scrolling) {
                        val delta = TimelineFollow.scrollToBottomDeltaPx(
                            lastVisibleIndex = frame.lastVisibleIndex,
                            lastItemIndex = frame.lastItemIndex,
                            bottomGapPx = frame.bottomGapPx,
                            afterContentPaddingPx = frame.afterContentPaddingPx,
                        )
                        when {
                            delta == null -> listState.scrollToItem(frame.lastItemIndex)
                            delta > 0 -> listState.scrollBy(delta.toFloat())
                        }
                    }
                    wasScrolling = frame.scrolling
                }
        } finally {
            interactionJob.cancel()
        }
    }

    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(MaterialTheme.colorScheme.background)
            .testTag("chat_screen"),
    ) {
        WallpaperBackdrop(
            wallpaperId = state.wallpaper,
            customAvailable = state.customWallpaperAvailable,
            modifier = Modifier.fillMaxSize(),
        )
        Box(
            modifier = Modifier
                .fillMaxSize()
                .statusBarsPadding(),
        ) {
            if (timeline.isEmpty() && !state.directorActive && state.streamingText.isEmpty()) {
                SelectionContainer(modifier = Modifier.fillMaxSize()) {
                    Box(
                        modifier = Modifier
                            .fillMaxSize()
                            .padding(bottom = bottomContentPadding),
                    ) {
                        EmptyChatState(
                            modifier = Modifier
                                .align(Alignment.Center)
                                .widthIn(max = 360.dp)
                                .fillMaxWidth(),
                        )
                    }
                }
            } else {
                SelectionContainer(modifier = Modifier.fillMaxSize()) {
                    Box(modifier = Modifier.fillMaxSize()) {
                        LazyColumn(
                            state = listState,
                            modifier = Modifier
                                .align(Alignment.TopCenter)
                                .widthIn(max = 720.dp)
                                .fillMaxSize()
                                .testTag("timeline_list"),
                            contentPadding = PaddingValues(
                                start = 16.dp,
                                end = 16.dp,
                                top = 16.dp,
                                bottom = bottomContentPadding,
                            ),
                            verticalArrangement = Arrangement.spacedBy(20.dp),
                        ) {
                            items(items = timeline, key = { it.id }) { item ->
                                val workerNodeId = item.refId?.let { state.workerNodeId(it) }
                                TimelineRow(
                                    item = item,
                                    worker = item.refId?.let { state.worker(it, workerNodeId) },
                                    workerNodeId = workerNodeId,
                                    workerNodeLabel = state.nodeLabel(workerNodeId),
                                    onOpenWorker = openWorker,
                                )
                            }
                        }
                    }
                }
            }
            if (showFunctions || showContextDetails) {
                Box(
                    modifier = Modifier
                        .matchParentSize()
                        .background(MaterialTheme.colorScheme.scrim.copy(alpha = 0.22f))
                        .clickable(
                            interactionSource = remember { MutableInteractionSource() },
                            indication = null,
                            onClick = {
                                showFunctions = false
                                showContextDetails = false
                            },
                        )
                        .then(
                            if (showContextDetails) {
                                Modifier.semantics {
                                    contentDescription = contextDismissDescription
                                }
                            } else {
                                Modifier
                            },
                        )
                        .testTag(
                            if (showContextDetails) "context_detail_scrim" else "function_sheet_scrim",
                        ),
                )
                Box(
                    modifier = Modifier
                        .align(Alignment.BottomCenter)
                        .fillMaxWidth()
                        .bottomBarAndImePadding()
                        .padding(
                            start = 12.dp,
                            end = 12.dp,
                            top = 8.dp,
                            bottom = composerHeightDp + 8.dp,
                        ),
                    contentAlignment = Alignment.Center,
                ) {
                    if (showContextDetails) {
                        ContextUsagePanel(
                            lastPromptTokens = state.lastPromptTokens,
                            contextWindowTokens = state.agentSettings.model.contextWindowTokens,
                            triggerTokens = state.agentSettings.thresholdTokens,
                            providerName = ProviderCatalog.resolve(
                                state.agentSettings.providerId,
                            ).name,
                            modelName = state.agentSettings.model.name,
                            effort = state.agentSettings.effort,
                            thresholdPercent = state.agentSettings.contextThresholdPercent,
                            providerUsage = (state.providerUsage[currentProviderId]
                                as? ProviderUsageState.Ready)?.usage,
                            providerQuota = state.providerQuotas[currentProviderId],
                            nowEpochSeconds = container.nowEpochSeconds(),
                            modifier = Modifier
                                .widthIn(max = 720.dp)
                                .fillMaxWidth(),
                        )
                    } else {
                        FunctionPanel(
                            runningTasks = UiLogic.runningBadgeCount(state.workers),
                            onSelect = { item ->
                                showFunctions = false
                                viewModel.navigate(
                                    when (item) {
                                        FunctionItem.TASKS -> AppRoute.Tasks
                                        FunctionItem.SETTINGS -> AppRoute.Settings
                                    },
                                )
                            },
                            modifier = Modifier
                                .widthIn(max = 720.dp)
                                .fillMaxWidth(),
                        )
                    }
                }
            }
        }
        Box(
            modifier = Modifier
                .align(Alignment.BottomCenter)
                .fillMaxWidth()
                .bottomBarAndImePadding(),
        ) {
            ComposerBar(
                state = state,
                functionsOpen = showFunctions,
                contextDetailsOpen = showContextDetails,
                onDraftChange = { value ->
                    if (value.isNotEmpty()) showFunctions = false
                    showContextDetails = false
                    viewModel.onDraftChange(value)
                },
                onOpenFunctions = {
                    showContextDetails = false
                    showFunctions = !showFunctions
                },
                onToggleContextDetails = {
                    showFunctions = false
                    showContextDetails = !showContextDetails
                },
                onSend = {
                    showFunctions = false
                    showContextDetails = false
                    viewModel.sendDraft()
                },
                onHeightChanged = { height ->
                    composerHeightPx = height
                    onComposerHeightChanged(height)
                },
            )
        }
    }
}

/** Snapshot of what the auto-follow decision needs from one timeline layout pass. */
private data class FollowFrame(
    val lastItemIndex: Int,
    val lastVisibleIndex: Int?,
    val bottomGapPx: Int,
    val afterContentPaddingPx: Int,
    val canScrollForward: Boolean,
    val scrolling: Boolean,
)

