package app.collab.ui

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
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
import androidx.compose.foundation.layout.navigationBarsPadding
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
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.Send
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import app.collab.AppRoute
import app.collab.CollabUiState
import app.collab.CollabViewModel
import app.collab.ComposerAction
import app.collab.FunctionItem
import app.collab.R
import app.collab.TimelineItem
import app.collab.UiLogic
import app.collab.data.ChatStore
import app.collab.model.WorkerSnapshot
import kotlinx.coroutines.launch

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun ChatScreen(
    state: CollabUiState,
    viewModel: CollabViewModel,
    onComposerHeightChanged: (Int) -> Unit = {},
) {
    var showFunctions by rememberSaveable { mutableStateOf(false) }
    val listState = rememberLazyListState()
    var initialScrolled by rememberSaveable { mutableStateOf(false) }
    val timeline = state.timeline
    val lastIndex = timeline.lastIndex
    val scope = rememberCoroutineScope()

    LaunchedEffect(timeline.size, lastIndex) {
        if (lastIndex < 0) return@LaunchedEffect
        if (!initialScrolled) {
            listState.scrollToItem(lastIndex)
            initialScrolled = true
        } else {
            val visible = listState.layoutInfo.visibleItemsInfo
            val total = listState.layoutInfo.totalItemsCount
            val nearBottom = visible.isEmpty() ||
                (visible.last().index >= total - 2)
            if (nearBottom) {
                listState.animateScrollToItem(lastIndex)
            }
        }
    }
    LaunchedEffect(state.streamingText.isNotEmpty(), state.streamingText.length) {
        if (state.streamingText.isEmpty()) return@LaunchedEffect
        val visible = listState.layoutInfo.visibleItemsInfo
        val total = listState.layoutInfo.totalItemsCount
        val nearBottom = visible.isEmpty() || visible.last().index >= total - 3
        if (nearBottom && timeline.isNotEmpty()) {
            listState.scrollToItem(timeline.lastIndex)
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
                if (timeline.isEmpty() && !state.directorRunning && state.streamingText.isEmpty()) {
                    EmptyChatState(
                        modifier = Modifier
                            .align(Alignment.Center)
                            .widthIn(max = 360.dp)
                            .fillMaxWidth(),
                    )
                } else {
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
                                onOpenWorker = { id -> viewModel.navigate(AppRoute.WorkerDetail(id)) },
                            )
                        }
                    }
                }
            }
            ComposerBar(
                state = state,
                onDraftChange = viewModel::onDraftChange,
                onOpenFunctions = { showFunctions = true },
                onSend = viewModel::sendDraft,
                onStop = viewModel::stopDirector,
                onHeightChanged = onComposerHeightChanged,
            )
        }
    }

    if (showFunctions) {
        FunctionSheet(
            runningTasks = UiLogic.runningBadgeCount(state.workers),
            onDismiss = { showFunctions = false },
            onSelect = { item ->
                showFunctions = false
                val route = when (item) {
                    FunctionItem.TASKS -> AppRoute.Tasks
                    FunctionItem.DOCUMENTS -> AppRoute.Documents
                    FunctionItem.SETTINGS -> AppRoute.Settings
                }
                scope.launch {
                    // Let the sheet dismiss before swapping the full-screen destination.
                    viewModel.navigate(route)
                }
            },
        )
    }
}

@Composable
private fun EmptyChatState(modifier: Modifier = Modifier) {
    Column(
        modifier = modifier
            .padding(horizontal = 32.dp, vertical = 24.dp)
            .testTag("empty_state"),
        verticalArrangement = Arrangement.Center,
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        AgentMark(size = 52.dp)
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
    worker: WorkerSnapshot?,
    onOpenWorker: (String) -> Unit,
) {
    when (item.role) {
        ChatStore.ROLE_USER -> UserBubble(item)
        ChatStore.ROLE_TASK -> TaskCard(item, worker, onOpenWorker)
        else -> AssistantRow(item)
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
            AgentMark(size = 18.dp)
            Spacer(Modifier.width(7.dp))
            Text(
                text = stringResource(R.string.agent_name),
                style = MaterialTheme.typography.labelMedium,
                fontSize = 12.sp,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                fontWeight = FontWeight.SemiBold,
            )
        }
        Spacer(Modifier.height(6.dp))
        if (!item.reasoning.isNullOrBlank() && item.status != ChatStore.STATUS_ERROR_NO_KEY &&
            item.status != ChatStore.STATUS_ERROR
        ) {
            ReasoningDisclosure(itemId = item.id, reasoning = item.reasoning)
            Spacer(Modifier.height(2.dp))
        }
        when {
            item.status == ChatStore.STATUS_ERROR_NO_KEY -> {
                ErrorMessage(text = stringResource(R.string.error_no_api_key))
            }

            item.status == ChatStore.STATUS_ERROR -> {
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
                    MarkdownText(
                        markdown = item.content,
                        color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.72f),
                    )
                    Spacer(Modifier.height(4.dp))
                }
                Text(
                    text = stringResource(R.string.message_stopped),
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }

            item.streaming && item.content.isBlank() -> {
                Row(
                    modifier = Modifier.heightIn(min = 28.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    CircularProgressIndicator(
                        modifier = Modifier.size(14.dp),
                        strokeWidth = 1.8.dp,
                        color = MaterialTheme.colorScheme.primary,
                    )
                    Spacer(Modifier.width(9.dp))
                    Text(
                        text = stringResource(R.string.composer_thinking),
                        style = MaterialTheme.typography.bodyMedium,
                        fontSize = 14.sp,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }

            else -> {
                MarkdownText(
                    markdown = item.content,
                    color = MaterialTheme.colorScheme.onSurface,
                    fontSize = 15.sp,
                )
            }
        }
    }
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
private fun ReasoningDisclosure(itemId: String, reasoning: String) {
    var expanded by rememberSaveable(itemId) { mutableStateOf(false) }
    val label = stringResource(R.string.agent_reasoning_label)
    val description = stringResource(
        if (expanded) R.string.agent_reasoning_hide else R.string.agent_reasoning_show,
    )
    Column(modifier = Modifier.fillMaxWidth()) {
        Row(
            modifier = Modifier
                .heightIn(min = 48.dp)
                .clip(RoundedCornerShape(10.dp))
                .clickable(role = Role.Button) { expanded = !expanded }
                .semantics { contentDescription = description }
                .testTag("agent_reasoning_toggle")
                .padding(end = 8.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Icon(
                painter = painterResource(R.drawable.ic_chevron_right),
                contentDescription = null,
                tint = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier
                    .size(15.dp)
                    .rotate(if (expanded) 90f else 0f),
            )
            Spacer(Modifier.width(4.dp))
            Text(
                text = label,
                style = MaterialTheme.typography.labelMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                fontWeight = FontWeight.Medium,
            )
        }
        if (expanded) {
            Surface(
                shape = RoundedCornerShape(12.dp),
                color = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.6f),
                contentColor = MaterialTheme.colorScheme.onSurfaceVariant,
                tonalElevation = 0.dp,
                modifier = Modifier.fillMaxWidth(),
            ) {
                Text(
                    text = reasoning,
                    style = MaterialTheme.typography.bodySmall,
                    fontSize = 12.5.sp,
                    lineHeight = 19.5.sp,
                    modifier = Modifier.padding(horizontal = 12.dp, vertical = 10.dp),
                )
            }
        }
    }
}

@Composable
private fun TaskCard(
    item: TimelineItem,
    worker: WorkerSnapshot?,
    onOpenWorker: (String) -> Unit,
) {
    val workerId = item.refId
    val title = worker?.name?.takeIf { it.isNotBlank() }
        ?: item.title
        ?: stringResource(R.string.task_card_title)
    val status = worker?.status ?: item.status
    val brief = worker?.brief?.takeIf { it.isNotBlank() } ?: item.content
    val activity = worker?.currentActivity?.takeIf { it.isNotBlank() }
    val result = worker?.result?.takeIf { it.isNotBlank() }
    val error = worker?.error?.takeIf { it.isNotBlank() }
    val statusColor = workerStatusColor(status)
    val shape = RoundedCornerShape(16.dp)
    val clickModifier = if (workerId != null) {
        Modifier
            .clip(shape)
            .clickable(role = Role.Button) { onOpenWorker(workerId) }
    } else {
        Modifier
    }
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .clip(shape)
            .background(MaterialTheme.colorScheme.surface)
            .border(1.dp, LocalCollabColors.current.cardBorder, shape)
            .heightIn(min = 56.dp)
            .then(clickModifier)
            .padding(horizontal = 14.dp, vertical = 12.dp)
            .testTag("timeline_task"),
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            StatusDot(color = statusColor, size = 7.dp)
            Spacer(Modifier.width(8.dp))
            Text(
                text = title,
                style = MaterialTheme.typography.titleSmall,
                fontWeight = FontWeight.SemiBold,
                color = MaterialTheme.colorScheme.onSurface,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f),
            )
            Spacer(Modifier.width(8.dp))
            Text(
                text = workerStatusLabel(status),
                style = MaterialTheme.typography.labelMedium,
                color = statusColor,
                maxLines = 1,
            )
        }
        if (brief.isNotBlank()) {
            Spacer(Modifier.height(6.dp))
            Text(
                text = brief,
                style = MaterialTheme.typography.bodySmall,
                fontSize = 12.5.sp,
                lineHeight = 19.sp,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
            )
        }
        when {
            error != null -> {
                Spacer(Modifier.height(4.dp))
                Text(
                    text = stringResource(R.string.worker_error_label, error),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.error,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                )
            }

            result != null -> {
                Spacer(Modifier.height(4.dp))
                Text(
                    text = stringResource(R.string.worker_result_label, result),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurface,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                )
            }

            activity != null -> {
                Spacer(Modifier.height(4.dp))
                Text(
                    text = activity,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.85f),
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
    }
}

@Composable
fun workerStatusLabel(status: String): String {
    val res = when (status) {
        "queued" -> R.string.worker_status_queued
        "running" -> R.string.worker_status_running
        "idle" -> R.string.worker_status_idle
        "failed" -> R.string.worker_status_failed
        "interrupted" -> R.string.worker_status_interrupted
        "cancelled" -> R.string.worker_status_cancelled
        "dead" -> R.string.worker_status_dead
        else -> R.string.worker_status_unknown
    }
    return stringResource(res)
}

@Composable
private fun ComposerBar(
    state: CollabUiState,
    onDraftChange: (String) -> Unit,
    onOpenFunctions: () -> Unit,
    onSend: () -> Unit,
    onStop: () -> Unit,
    onHeightChanged: (Int) -> Unit,
) {
    val action = UiLogic.composerAction(state.draft, state.directorRunning)
    val actionDescription = when (action) {
        ComposerAction.FUNCTIONS -> stringResource(R.string.composer_functions_description)
        ComposerAction.SEND -> stringResource(R.string.composer_send_description)
        ComposerAction.STOP -> stringResource(R.string.composer_stop_description)
    }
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
                modifier = Modifier.padding(start = 18.dp, end = 4.dp, top = 2.dp, bottom = 2.dp),
                verticalAlignment = Alignment.Bottom,
            ) {
                BasicTextField(
                    value = state.draft,
                    onValueChange = onDraftChange,
                    modifier = Modifier
                        .weight(1f)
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
                        imeAction = if (action == ComposerAction.SEND) ImeAction.Send else ImeAction.Default,
                    ),
                    keyboardActions = KeyboardActions(
                        onSend = { if (action == ComposerAction.SEND) onSend() },
                    ),
                    decorationBox = { innerTextField ->
                        Box(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(vertical = 13.dp),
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
                            contentDescription = actionDescription
                            role = Role.Button
                        }
                        .clip(CircleShape)
                        .clickable(
                            role = Role.Button,
                            onClick = {
                                when (action) {
                                    ComposerAction.FUNCTIONS -> onOpenFunctions()
                                    ComposerAction.SEND -> onSend()
                                    ComposerAction.STOP -> onStop()
                                }
                            },
                        ),
                    contentAlignment = Alignment.Center,
                ) {
                    val actionBackground = when (action) {
                        ComposerAction.FUNCTIONS -> MaterialTheme.colorScheme.surfaceVariant
                        ComposerAction.SEND -> MaterialTheme.colorScheme.primary
                        ComposerAction.STOP -> MaterialTheme.colorScheme.error
                    }
                    val actionContent = when (action) {
                        ComposerAction.FUNCTIONS -> MaterialTheme.colorScheme.onSurface
                        ComposerAction.SEND -> MaterialTheme.colorScheme.onPrimary
                        ComposerAction.STOP -> MaterialTheme.colorScheme.onError
                    }
                    Box(
                        modifier = Modifier
                            .size(44.dp)
                            .clip(CircleShape)
                            .background(actionBackground),
                        contentAlignment = Alignment.Center,
                    ) {
                        when (action) {
                            ComposerAction.FUNCTIONS -> FunctionGridGlyph(
                                size = 18.dp,
                                color = actionContent,
                            )

                            ComposerAction.SEND -> Icon(
                                imageVector = Icons.AutoMirrored.Filled.Send,
                                contentDescription = null,
                                tint = actionContent,
                                modifier = Modifier.size(19.dp),
                            )

                            ComposerAction.STOP -> StopGlyph(
                                size = 16.dp,
                                color = actionContent,
                            )
                        }
                    }
                }
            }
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun FunctionSheet(
    runningTasks: Int,
    onDismiss: () -> Unit,
    onSelect: (FunctionItem) -> Unit,
) {
    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    ModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = sheetState,
        containerColor = MaterialTheme.colorScheme.surface,
        contentColor = MaterialTheme.colorScheme.onSurface,
        scrimColor = MaterialTheme.colorScheme.scrim.copy(alpha = 0.42f),
        tonalElevation = 0.dp,
        shape = RoundedCornerShape(topStart = 28.dp, topEnd = 28.dp),
        dragHandle = null,
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(start = 16.dp, end = 16.dp, top = 26.dp, bottom = 26.dp)
                .navigationBarsPadding()
                .testTag("function_sheet"),
        ) {
            // Four-column grid: Tasks, Documents, Settings, then an empty fourth cell. No title.
            Row(
                modifier = Modifier
                    .fillMaxWidth()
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
                Box(
                    modifier = Modifier
                        .weight(1f)
                        .heightIn(min = 92.dp)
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
            FunctionItem.DOCUMENTS -> R.string.function_documents
            FunctionItem.SETTINGS -> R.string.function_settings
        },
    )
    val tag = when (item) {
        FunctionItem.TASKS -> "function_item_tasks"
        FunctionItem.DOCUMENTS -> "function_item_documents"
        FunctionItem.SETTINGS -> "function_item_settings"
    }
    val palette = LocalCollabColors.current
    Column(
        modifier = modifier
            .heightIn(min = 92.dp)
            .clip(RoundedCornerShape(18.dp))
            .clickable(role = Role.Button, onClick = onClick)
            .padding(horizontal = 2.dp, vertical = 8.dp)
            .testTag(tag),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.Top,
    ) {
        Box(contentAlignment = Alignment.TopEnd) {
            CraftFunctionIcon(item = item, size = 52.dp)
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
        Spacer(Modifier.height(10.dp))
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
