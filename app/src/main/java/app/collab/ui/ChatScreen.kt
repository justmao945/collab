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
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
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
import app.collab.CollabUiState
import app.collab.CollabViewModel
import app.collab.FunctionItem
import app.collab.R
import app.collab.StreamPacing
import app.collab.TimelineFollow
import app.collab.TimelineItem
import app.collab.UiLogic
import app.collab.data.ChatStore
import app.collab.director.DirectorPhase
import app.collab.model.WorkerDisplay
import app.collab.model.WorkerSummary
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.isActive

@Composable
fun ChatScreen(
    state: CollabUiState,
    viewModel: CollabViewModel,
    onComposerHeightChanged: (Int) -> Unit = {},
) {
    var showFunctions by rememberSaveable { mutableStateOf(false) }
    val listState = rememberLazyListState()
    val timeline = state.timeline
    val density = LocalDensity.current
    val followThresholdPx = with(density) { TimelineFollow.BOTTOM_THRESHOLD_DP.dp.roundToPx() }

    BackHandler(enabled = showFunctions) {
        showFunctions = false
    }

    // Single stick-to-bottom mechanism for the timeline. The latch is re-evaluated only when a
    // scroll settles, so streaming growth never disengages it, while a user scroll away from the
    // end releases it until the user scrolls back. New rows, streaming length, composer growth
    // and IME insets all arrive here as layout changes and are followed only while latched.
    LaunchedEffect(listState, followThresholdPx) {
        var following = true
        var wasScrolling = false
        snapshotFlow {
            val info = listState.layoutInfo
            val lastVisible = info.visibleItemsInfo.lastOrNull()
            FollowFrame(
                lastItemIndex = info.totalItemsCount - 1,
                lastVisibleIndex = lastVisible?.index,
                bottomGapPx = lastVisible?.let { info.viewportEndOffset - (it.offset + it.size) }
                    ?: 0,
                afterContentPaddingPx = info.afterContentPadding,
                canScrollForward = listState.canScrollForward,
                scrolling = listState.isScrollInProgress,
            )
        }
            .distinctUntilChanged()
            .collect { frame ->
                if (wasScrolling && !frame.scrolling) {
                    following = TimelineFollow.isNearBottom(
                        lastVisibleIndex = frame.lastVisibleIndex,
                        lastItemIndex = frame.lastItemIndex,
                        bottomGapPx = frame.bottomGapPx,
                        canScrollForward = frame.canScrollForward,
                        thresholdPx = followThresholdPx,
                    )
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
    }

    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(MaterialTheme.colorScheme.background)
            .testTag("chat_screen"),
    ) {
        Column(
            modifier = Modifier
                .fillMaxSize()
                .statusBarsPadding()
                .bottomBarAndImePadding(),
        ) {
            Box(
                modifier = Modifier
                    .weight(1f)
                    .fillMaxWidth(),
            ) {
                if (timeline.isEmpty() && !state.directorActive && state.streamingText.isEmpty()) {
                    SelectionContainer(modifier = Modifier.fillMaxSize()) {
                        Box(modifier = Modifier.fillMaxSize()) {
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
                                    bottom = 12.dp,
                                ),
                                verticalArrangement = Arrangement.spacedBy(20.dp),
                            ) {
                                items(items = timeline, key = { it.id }) { item ->
                                    TimelineRow(
                                        item = item,
                                        worker = item.refId?.let { state.worker(it) },
                                        onOpenWorker = { id ->
                                            viewModel.navigate(AppRoute.WorkerDetail(id))
                                        },
                                    )
                                }
                            }
                        }
                    }
                }
                if (showFunctions) {
                    Box(
                        modifier = Modifier
                            .matchParentSize()
                            .background(MaterialTheme.colorScheme.scrim.copy(alpha = 0.22f))
                            .clickable(
                                interactionSource = remember { MutableInteractionSource() },
                                indication = null,
                                onClick = { showFunctions = false },
                            )
                            .testTag("function_sheet_scrim"),
                    )
                    Box(
                        modifier = Modifier
                            .align(Alignment.BottomCenter)
                            .fillMaxWidth()
                            .padding(horizontal = 12.dp, vertical = 8.dp),
                        contentAlignment = Alignment.Center,
                    ) {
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
            ComposerBar(
                state = state,
                onDraftChange = { value ->
                    if (value.isNotEmpty()) showFunctions = false
                    viewModel.onDraftChange(value)
                },
                onOpenFunctions = { showFunctions = !showFunctions },
                onSend = {
                    showFunctions = false
                    viewModel.sendDraft()
                },
                onHeightChanged = onComposerHeightChanged,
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

@Composable
private fun EmptyChatState(modifier: Modifier = Modifier) {
    Column(
        modifier = modifier
            .padding(horizontal = 32.dp, vertical = 24.dp)
            .testTag("empty_state"),
        verticalArrangement = Arrangement.Center,
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        AgentMark(size = 64.dp)
        Spacer(Modifier.height(18.dp))
        Text(
            text = stringResource(R.string.welcome_title),
            style = MaterialTheme.typography.headlineSmall,
            fontSize = 26.sp,
            lineHeight = 32.sp,
            letterSpacing = (-0.3).sp,
            fontWeight = FontWeight.SemiBold,
            color = MaterialTheme.colorScheme.onBackground,
        )
        Spacer(Modifier.height(8.dp))
        Text(
            text = stringResource(R.string.welcome_message),
            style = MaterialTheme.typography.bodyMedium,
            fontSize = 14.5.sp,
            lineHeight = 22.sp,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            textAlign = TextAlign.Center,
        )
    }
}

@Composable
private fun TimelineRow(
    item: TimelineItem,
    worker: WorkerSummary?,
    onOpenWorker: (String) -> Unit,
) {
    when (item.role) {
        ChatStore.ROLE_USER -> UserBubble(item)
        ChatStore.ROLE_TASK -> TaskCard(item, worker, onOpenWorker)
        ChatStore.ROLE_EVENT -> WorkerEventRow(item)
        else -> AssistantRow(item)
    }
}

/** Subtle system/event row for an accepted worker completion notice (name only, no payload). */
@Composable
private fun WorkerEventRow(item: TimelineItem) {
    Box(
        modifier = Modifier
            .fillMaxWidth()
            .testTag("timeline_worker_event"),
        contentAlignment = Alignment.Center,
    ) {
        Text(
            text = stringResource(R.string.timeline_worker_completion, item.content),
            style = MaterialTheme.typography.labelSmall,
            fontSize = 12.sp,
            lineHeight = 16.sp,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            textAlign = TextAlign.Center,
        )
    }
}

@Composable
private fun UserBubble(item: TimelineItem) {
    val palette = LocalCollabColors.current
    Box(
        modifier = Modifier
            .fillMaxWidth()
            .testTag("timeline_user"),
    ) {
        Surface(
            shape = RoundedCornerShape(
                topStart = 20.dp,
                topEnd = 20.dp,
                bottomEnd = 6.dp,
                bottomStart = 20.dp,
            ),
            color = palette.userBubble,
            contentColor = palette.onUserBubble,
            tonalElevation = 0.dp,
            shadowElevation = 0.dp,
            modifier = Modifier
                .align(Alignment.TopEnd)
                .widthIn(max = 296.dp),
        ) {
            Text(
                text = item.content,
                style = MaterialTheme.typography.bodyLarge,
                fontSize = 15.sp,
                lineHeight = 23.sp,
                modifier = Modifier.padding(horizontal = 15.dp, vertical = 10.dp),
            )
        }
    }
}

@Composable
private fun AssistantRow(item: TimelineItem) {
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .testTag("timeline_assistant"),
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            AgentMark(size = 24.dp)
            Spacer(Modifier.width(7.dp))
            Text(
                text = stringResource(R.string.agent_name),
                style = MaterialTheme.typography.labelMedium,
                fontSize = 13.sp,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                fontWeight = FontWeight.SemiBold,
            )
        }
        when {
            item.status == ChatStore.STATUS_ERROR_NO_KEY -> {
                Spacer(Modifier.height(6.dp))
                ErrorMessage(text = stringResource(R.string.error_no_api_key))
            }

            item.status == ChatStore.STATUS_ERROR -> {
                Spacer(Modifier.height(6.dp))
                ErrorMessage(
                    text = if (item.content.isBlank()) {
                        stringResource(R.string.message_error_generic)
                    } else {
                        stringResource(R.string.message_error_label, item.content)
                    },
                )
            }

            item.status == ChatStore.STATUS_STOPPED -> {
                if (item.content.isNotBlank()) {
                    Spacer(Modifier.height(6.dp))
                    MarkdownText(
                        markdown = item.content,
                        color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.72f),
                    )
                    Spacer(Modifier.height(4.dp))
                } else {
                    Spacer(Modifier.height(6.dp))
                }
                Text(
                    text = stringResource(R.string.message_stopped),
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }

            else -> {
                if (item.content.isNotBlank()) {
                    Spacer(Modifier.height(6.dp))
                    if (item.streaming) {
                        SmoothStreamingText(text = item.content)
                    } else {
                        MarkdownText(
                            markdown = item.content,
                            color = MaterialTheme.colorScheme.onSurface,
                            fontSize = 15.sp,
                        )
                    }
                }
                item.activePhase?.let { phase ->
                    if (item.content.isNotBlank()) {
                        Spacer(Modifier.height(8.dp))
                    } else {
                        Spacer(Modifier.height(4.dp))
                    }
                    DirectorActivityPill(phase)
                }
            }
        }
    }
}

/**
 * Reveals streamed characters at a steady frame-paced cadence instead of exposing each network
 * burst as one large jump. Compose Text keeps live updates cheap; the completed reply switches to
 * the native Markwon renderer once the round settles.
 */
@Composable
private fun SmoothStreamingText(
    text: String,
    modifier: Modifier = Modifier,
) {
    var revealed by remember { mutableIntStateOf(0) }
    val latestText = rememberUpdatedState(text)
    LaunchedEffect(Unit) {
        var position = 0f
        var lastFrame = withFrameNanos { it }
        while (isActive) {
            val frame = withFrameNanos { it }
            val elapsedMs = ((frame - lastFrame) / 1_000_000L).coerceAtLeast(0L)
            lastFrame = frame
            val targetLength = latestText.value.length
            if (targetLength < position) position = targetLength.toFloat()
            val next = StreamPacing.advance(position, targetLength, elapsedMs)
            if (next != position) {
                position = next
                val shown = position.toInt().coerceIn(0, targetLength)
                if (shown != revealed) revealed = shown
            }
        }
    }
    val visible = remember(text, revealed) {
        text.take(revealed.coerceIn(0, text.length))
    }
    val transition = rememberInfiniteTransition(label = "stream cursor")
    val cursorAlpha by transition.animateFloat(
        initialValue = 0.25f,
        targetValue = 0.9f,
        animationSpec = infiniteRepeatable(
            animation = tween(durationMillis = 700),
            repeatMode = RepeatMode.Reverse,
        ),
        label = "stream cursor alpha",
    )
    val primary = MaterialTheme.colorScheme.primary
    val display = remember(visible, cursorAlpha, primary) {
        buildAnnotatedString {
            append(visible)
            withStyle(SpanStyle(color = primary.copy(alpha = cursorAlpha))) {
                append("▍")
            }
        }
    }
    Text(
        text = display,
        modifier = modifier.testTag("assistant_stream_text"),
        style = MaterialTheme.typography.bodyLarge.copy(
            fontSize = 15.sp,
            lineHeight = 24.sp,
            color = MaterialTheme.colorScheme.onSurface,
        ),
    )
}

@Composable
private fun DirectorActivityPill(phase: DirectorPhase) {
    Surface(
        modifier = Modifier
            .testTag("assistant_activity")
            .semantics { liveRegion = LiveRegionMode.Polite },
        shape = CircleShape,
        color = MaterialTheme.colorScheme.surface,
        border = BorderStroke(1.dp, LocalCollabColors.current.cardBorder),
        tonalElevation = 0.dp,
        shadowElevation = 1.dp,
    ) {
        Row(
            modifier = Modifier.padding(horizontal = 12.dp, vertical = 7.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            CircularProgressIndicator(
                modifier = Modifier
                    .size(13.dp)
                    .testTag("assistant_activity_animation"),
                strokeWidth = 1.7.dp,
                color = MaterialTheme.colorScheme.primary,
            )
            Spacer(Modifier.width(6.dp))
            Text(
                text = stringResource(directorPhaseLabel(phase)),
                style = MaterialTheme.typography.labelMedium,
                fontSize = 12.sp,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.testTag("assistant_activity_status"),
            )
        }
    }
}

private fun directorPhaseLabel(phase: DirectorPhase): Int = when (phase) {
    DirectorPhase.THINKING -> R.string.director_thinking
    DirectorPhase.RESPONDING -> R.string.director_responding
    DirectorPhase.TOOL_CALLING -> R.string.director_calling_tools
}

@Composable
private fun ErrorMessage(text: String) {
    Surface(
        shape = RoundedCornerShape(14.dp),
        color = MaterialTheme.colorScheme.errorContainer,
        contentColor = MaterialTheme.colorScheme.onErrorContainer,
        tonalElevation = 0.dp,
        modifier = Modifier.fillMaxWidth(),
    ) {
        Text(
            text = text,
            style = MaterialTheme.typography.bodyMedium,
            fontSize = 14.sp,
            lineHeight = 21.sp,
            modifier = Modifier.padding(horizontal = 13.dp, vertical = 10.dp),
        )
    }
}

@Composable
private fun TaskCard(
    item: TimelineItem,
    worker: WorkerSummary?,
    onOpenWorker: (String) -> Unit,
) {
    val workerId = item.refId
    val title = worker?.name?.takeIf { it.isNotBlank() }
        ?: item.title?.takeIf { it.isNotBlank() }
        ?: workerId
        ?: stringResource(R.string.task_card_title)
    val status = worker?.status ?: item.status
    val activity = worker?.currentActivity?.takeIf { it.isNotBlank() }
    val error = worker?.error?.takeIf { it.isNotBlank() }
    // Legacy persisted task rows can contain old brief/result in item.content; always ignore it.
    val summary = when {
        error != null -> stringResource(R.string.worker_error_label, error)
        worker != null && activity != null -> activity
        worker != null -> "${WorkerDisplay.projectName(worker)} · ${WorkerDisplay.profileName(worker)}"
        else -> ""
    }
    val shape = RoundedCornerShape(18.dp)
    val clickableModifier = if (workerId != null) {
        Modifier.clickable(role = Role.Button) { onOpenWorker(workerId) }
    } else {
        Modifier
    }
    Box(
        modifier = Modifier
            .fillMaxWidth()
            .clip(shape)
            .background(MaterialTheme.colorScheme.surface)
            .border(1.dp, LocalCollabColors.current.cardBorder, shape)
            .then(clickableModifier)
            .testTag("timeline_task"),
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 12.dp, vertical = 12.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(11.dp),
        ) {
            WorkerGlyph(status = status, size = 40.dp)
            Column(
                modifier = Modifier.weight(1f),
                verticalArrangement = Arrangement.spacedBy(3.dp),
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Text(
                        text = title,
                        style = MaterialTheme.typography.titleSmall,
                        fontWeight = FontWeight.SemiBold,
                        color = MaterialTheme.colorScheme.onSurface,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f),
                    )
                    WorkerStatusPill(status = status)
                }
                if (summary.isNotBlank()) {
                    Text(
                        text = summary,
                        style = MaterialTheme.typography.bodySmall,
                        fontSize = 12.5.sp,
                        lineHeight = 18.sp,
                        color = if (error != null) {
                            MaterialTheme.colorScheme.error
                        } else {
                            MaterialTheme.colorScheme.onSurfaceVariant
                        },
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }
            if (workerId != null) {
                Icon(
                    painter = painterResource(R.drawable.ic_chevron_right),
                    contentDescription = null,
                    tint = LocalCollabColors.current.chevron,
                    modifier = Modifier.size(18.dp),
                )
            }
        }
    }
}

@Composable
private fun ComposerBar(
    state: CollabUiState,
    onDraftChange: (String) -> Unit,
    onOpenFunctions: () -> Unit,
    onSend: () -> Unit,
    onHeightChanged: (Int) -> Unit,
) {
    val canSend = UiLogic.canSend(state.draft)
    val functionsDescription = stringResource(R.string.composer_functions_description)
    val sendDescription = stringResource(R.string.composer_send_description)
    val placeholderText = stringResource(R.string.composer_placeholder)
    var focused by remember { mutableStateOf(false) }
    Box(
        modifier = Modifier
            .fillMaxWidth()
            .onSizeChanged { onHeightChanged(it.height) }
            .padding(start = 12.dp, end = 12.dp, top = 4.dp, bottom = 10.dp),
        contentAlignment = Alignment.Center,
    ) {
        Surface(
            modifier = Modifier
                .widthIn(max = 720.dp)
                .fillMaxWidth()
                .heightIn(min = 52.dp),
            shape = RoundedCornerShape(26.dp),
            color = MaterialTheme.colorScheme.surface,
            contentColor = MaterialTheme.colorScheme.onSurface,
            tonalElevation = 0.dp,
            shadowElevation = 8.dp,
            border = BorderStroke(
                width = 1.dp,
                color = if (focused) {
                    MaterialTheme.colorScheme.primary.copy(alpha = 0.55f)
                } else {
                    LocalCollabColors.current.cardBorder
                },
            ),
        ) {
            Row(
                modifier = Modifier.padding(horizontal = 4.dp, vertical = 2.dp),
                verticalAlignment = Alignment.Bottom,
            ) {
                Box(
                    modifier = Modifier
                        .size(48.dp)
                        .testTag("composer_functions_button")
                        .semantics {
                            contentDescription = functionsDescription
                            role = Role.Button
                        }
                        .clip(CircleShape)
                        .clickable(role = Role.Button, onClick = onOpenFunctions),
                    contentAlignment = Alignment.Center,
                ) {
                    Box(
                        modifier = Modifier
                            .size(44.dp)
                            .clip(CircleShape)
                            .background(MaterialTheme.colorScheme.surfaceVariant),
                        contentAlignment = Alignment.Center,
                    ) {
                        FunctionGridGlyph(
                            size = 18.dp,
                            color = MaterialTheme.colorScheme.onSurface,
                        )
                    }
                }
                BasicTextField(
                    value = state.draft,
                    onValueChange = onDraftChange,
                    modifier = Modifier
                        .weight(1f)
                        .onFocusChanged { focused = it.isFocused }
                        .semantics { contentDescription = placeholderText }
                        .testTag("composer_input"),
                    textStyle = TextStyle(
                        fontSize = 16.sp,
                        lineHeight = 22.sp,
                        color = MaterialTheme.colorScheme.onSurface,
                    ),
                    cursorBrush = SolidColor(MaterialTheme.colorScheme.primary),
                    maxLines = 5,
                    keyboardOptions = KeyboardOptions(
                        imeAction = if (canSend) ImeAction.Send else ImeAction.Default,
                    ),
                    keyboardActions = KeyboardActions(
                        onSend = { if (canSend) onSend() },
                    ),
                    decorationBox = { innerTextField ->
                        Box(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(horizontal = 4.dp, vertical = 13.dp),
                            contentAlignment = Alignment.CenterStart,
                        ) {
                            if (state.draft.isEmpty()) {
                                Text(
                                    text = placeholderText,
                                    fontSize = 16.sp,
                                    lineHeight = 22.sp,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.74f),
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                )
                            }
                            innerTextField()
                        }
                    },
                )
                Box(
                    modifier = Modifier
                        .size(48.dp)
                        .testTag("composer_action_button")
                        .semantics {
                            contentDescription = sendDescription
                            role = Role.Button
                        }
                        .clip(CircleShape)
                        .clickable(
                            enabled = canSend,
                            role = Role.Button,
                            onClick = onSend,
                        ),
                    contentAlignment = Alignment.Center,
                ) {
                    Box(
                        modifier = Modifier
                            .size(44.dp)
                            .clip(CircleShape)
                            .background(
                                if (canSend) {
                                    MaterialTheme.colorScheme.primary
                                } else {
                                    MaterialTheme.colorScheme.surfaceVariant
                                },
                            ),
                        contentAlignment = Alignment.Center,
                    ) {
                        Icon(
                            imageVector = Icons.AutoMirrored.Filled.Send,
                            contentDescription = null,
                            tint = if (canSend) {
                                MaterialTheme.colorScheme.onPrimary
                            } else {
                                MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.55f)
                            },
                            modifier = Modifier.size(19.dp),
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun FunctionPanel(
    runningTasks: Int,
    onSelect: (FunctionItem) -> Unit,
    modifier: Modifier = Modifier,
) {
    Surface(
        modifier = modifier.testTag("function_sheet"),
        shape = RoundedCornerShape(20.dp),
        color = MaterialTheme.colorScheme.surface,
        contentColor = MaterialTheme.colorScheme.onSurface,
        border = BorderStroke(1.dp, LocalCollabColors.current.cardBorder),
        tonalElevation = 0.dp,
        shadowElevation = 12.dp,
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 8.dp, vertical = 8.dp)
                .testTag("function_sheet_grid"),
            verticalAlignment = Alignment.Top,
        ) {
            for (item in UiLogic.functionItems) {
                FunctionGridItem(
                    item = item,
                    badgeCount = if (item == FunctionItem.TASKS) runningTasks else 0,
                    onClick = { onSelect(item) },
                    modifier = Modifier.weight(1f),
                )
            }
            repeat(4 - UiLogic.functionItems.size) {
                Box(
                    modifier = Modifier
                        .weight(1f)
                        .heightIn(min = 82.dp)
                        .testTag("function_sheet_spacer"),
                )
            }
        }
    }
}

@Composable
private fun FunctionGridItem(
    item: FunctionItem,
    badgeCount: Int,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val label = stringResource(
        when (item) {
            FunctionItem.TASKS -> R.string.function_tasks
            FunctionItem.SETTINGS -> R.string.function_settings
        },
    )
    val tag = when (item) {
        FunctionItem.TASKS -> "function_item_tasks"
        FunctionItem.SETTINGS -> "function_item_settings"
    }
    val palette = LocalCollabColors.current
    Column(
        modifier = modifier
            .heightIn(min = 82.dp)
            .clip(RoundedCornerShape(18.dp))
            .clickable(role = Role.Button, onClick = onClick)
            .padding(horizontal = 2.dp, vertical = 6.dp)
            .testTag(tag),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.Top,
    ) {
        Box(contentAlignment = Alignment.TopEnd) {
            CraftFunctionIcon(item = item, size = 48.dp)
            if (badgeCount > 0) {
                val badgeDescription = stringResource(R.string.function_badge_description, badgeCount)
                Box(
                    modifier = Modifier
                        .offset(x = 7.dp, y = (-5).dp)
                        .defaultMinSize(minWidth = 18.dp, minHeight = 18.dp)
                        .clip(CircleShape)
                        .background(palette.badge)
                        .semantics { contentDescription = badgeDescription }
                        .padding(horizontal = 5.dp, vertical = 1.dp)
                        .testTag("function_badge_tasks"),
                    contentAlignment = Alignment.Center,
                ) {
                    Text(
                        text = badgeCount.toString(),
                        style = MaterialTheme.typography.labelSmall,
                        fontSize = 10.sp,
                        lineHeight = 13.sp,
                        fontWeight = FontWeight.Bold,
                        color = palette.onBadge,
                    )
                }
            }
        }
        Spacer(Modifier.height(8.dp))
        Text(
            text = label,
            style = MaterialTheme.typography.bodySmall,
            fontSize = 12.5.sp,
            lineHeight = 16.sp,
            fontWeight = FontWeight.Medium,
            color = MaterialTheme.colorScheme.onSurface,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            textAlign = TextAlign.Center,
        )
    }
}
