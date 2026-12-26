package app.collab.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imePadding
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
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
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
                    EmptyChatState(modifier = Modifier.fillMaxSize())
                } else {
                    LazyColumn(
                        state = listState,
                        modifier = Modifier
                            .fillMaxSize()
                            .testTag("timeline_list"),
                        contentPadding = PaddingValues(start = 16.dp, end = 16.dp, top = 14.dp, bottom = 10.dp),
                        verticalArrangement = Arrangement.spacedBy(18.dp),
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
            .padding(32.dp)
            .testTag("empty_state"),
        verticalArrangement = Arrangement.Center,
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        AgentMark(size = 46.dp)
        Spacer(Modifier.height(14.dp))
        Text(
            text = stringResource(R.string.welcome_title),
            style = MaterialTheme.typography.titleLarge,
            fontWeight = FontWeight.SemiBold,
            color = MaterialTheme.colorScheme.onBackground,
        )
        Spacer(Modifier.height(6.dp))
        Text(
            text = stringResource(R.string.welcome_message),
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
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
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .testTag("timeline_user"),
        horizontalArrangement = Arrangement.End,
    ) {
        Surface(
            shape = RoundedCornerShape(topStart = 18.dp, topEnd = 18.dp, bottomEnd = 6.dp, bottomStart = 18.dp),
            color = MaterialTheme.colorScheme.primary,
            contentColor = MaterialTheme.colorScheme.onPrimary,
            modifier = Modifier.widthIn(max = 312.dp),
        ) {
            Text(
                text = item.content,
                style = MaterialTheme.typography.bodyLarge,
                fontSize = 15.sp,
                modifier = Modifier.padding(horizontal = 14.dp, vertical = 10.dp),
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
            AgentMark(size = 20.dp)
            Spacer(Modifier.width(7.dp))
            Text(
                text = stringResource(R.string.agent_name),
                style = MaterialTheme.typography.labelMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                fontWeight = FontWeight.Medium,
            )
        }
        Spacer(Modifier.height(6.dp))
        when {
            item.status == ChatStore.STATUS_ERROR_NO_KEY -> {
                Surface(
                    shape = RoundedCornerShape(14.dp),
                    color = MaterialTheme.colorScheme.errorContainer,
                    contentColor = MaterialTheme.colorScheme.onErrorContainer,
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Text(
                        text = stringResource(R.string.error_no_api_key),
                        style = MaterialTheme.typography.bodyMedium,
                        modifier = Modifier.padding(12.dp),
                    )
                }
            }

            item.status == ChatStore.STATUS_ERROR -> {
                Surface(
                    shape = RoundedCornerShape(14.dp),
                    color = MaterialTheme.colorScheme.errorContainer,
                    contentColor = MaterialTheme.colorScheme.onErrorContainer,
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Text(
                        text = if (item.content.isBlank()) {
                            stringResource(R.string.message_error_generic)
                        } else {
                            stringResource(R.string.message_error_label, item.content)
                        },
                        style = MaterialTheme.typography.bodyMedium,
                        modifier = Modifier.padding(12.dp),
                    )
                }
            }

            item.status == ChatStore.STATUS_STOPPED -> {
                if (item.content.isNotBlank()) {
                    MarkdownText(
                        markdown = item.content,
                        color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.75f),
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
                Row(verticalAlignment = Alignment.CenterVertically) {
                    CircularProgressIndicator(
                        modifier = Modifier.size(14.dp),
                        strokeWidth = 2.dp,
                        color = MaterialTheme.colorScheme.primary,
                    )
                    Spacer(Modifier.width(8.dp))
                    Text(
                        text = stringResource(R.string.composer_thinking),
                        style = MaterialTheme.typography.bodyMedium,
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
private fun TaskCard(
    item: TimelineItem,
    worker: WorkerSnapshot?,
    onOpenWorker: (String) -> Unit,
) {
    val workerId = item.refId
    val title = worker?.name?.takeIf { it.isNotBlank() } ?: item.title ?: stringResource(R.string.task_card_title)
    val status = worker?.status ?: item.status
    val brief = worker?.brief?.takeIf { it.isNotBlank() } ?: item.content
    val activity = worker?.currentActivity?.takeIf { it.isNotBlank() }
    val result = worker?.result?.takeIf { it.isNotBlank() }
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(16.dp))
            .background(MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.55f))
            .then(
                if (workerId != null) {
                    Modifier.clickable { onOpenWorker(workerId) }
                } else {
                    Modifier
                },
            )
            .padding(horizontal = 12.dp, vertical = 10.dp)
            .testTag("timeline_task"),
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(
                text = stringResource(R.string.task_card_title).uppercase(),
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                fontWeight = FontWeight.SemiBold,
            )
            Spacer(Modifier.width(8.dp))
            Text(
                text = title,
                style = MaterialTheme.typography.bodyMedium,
                fontWeight = FontWeight.Medium,
                color = MaterialTheme.colorScheme.onSurface,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f),
            )
            Text(
                text = workerStatusLabel(status),
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        if (brief.isNotBlank()) {
            Spacer(Modifier.height(4.dp))
            Text(
                text = brief,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
            )
        }
        if (!activity.isNullOrBlank()) {
            Spacer(Modifier.height(4.dp))
            Text(
                text = activity,
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
            )
        }
        if (!result.isNullOrBlank()) {
            Spacer(Modifier.height(4.dp))
            Text(
                text = stringResource(R.string.worker_result_label, result),
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
            )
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
) {
    val action = UiLogic.composerAction(state.draft, state.directorRunning)
    val actionDescription = when (action) {
        ComposerAction.FUNCTIONS -> stringResource(R.string.composer_functions_description)
        ComposerAction.SEND -> stringResource(R.string.composer_send_description)
        ComposerAction.STOP -> stringResource(R.string.composer_stop_description)
    }
    Box(
        modifier = Modifier
            .fillMaxWidth()
            .padding(start = 12.dp, end = 12.dp, top = 6.dp, bottom = 10.dp),
    ) {
        Surface(
            modifier = Modifier
                .fillMaxWidth()
                .heightIn(min = 52.dp),
            shape = RoundedCornerShape(26.dp),
            color = MaterialTheme.colorScheme.surface,
            tonalElevation = 2.dp,
            shadowElevation = 8.dp,
        ) {
            Row(
                modifier = Modifier.padding(start = 18.dp, end = 6.dp, top = 2.dp, bottom = 2.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                BasicTextField(
                    value = state.draft,
                    onValueChange = onDraftChange,
                    modifier = Modifier
                        .weight(1f)
                        .padding(vertical = 12.dp)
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
                        Box(contentAlignment = Alignment.CenterStart) {
                            if (state.draft.isEmpty()) {
                                Text(
                                    text = stringResource(R.string.composer_placeholder),
                                    fontSize = 16.sp,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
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
                    Box(
                        modifier = Modifier
                            .size(40.dp)
                            .clip(CircleShape)
                            .background(
                                if (action == ComposerAction.STOP) {
                                    MaterialTheme.colorScheme.error
                                } else {
                                    MaterialTheme.colorScheme.primary
                                },
                            ),
                        contentAlignment = Alignment.Center,
                    ) {
                        when (action) {
                            ComposerAction.FUNCTIONS -> FunctionGridGlyph(size = 18.dp)
                            ComposerAction.SEND -> Icon(
                                imageVector = Icons.AutoMirrored.Filled.Send,
                                contentDescription = null,
                                tint = MaterialTheme.colorScheme.onPrimary,
                                modifier = Modifier.size(19.dp),
                            )

                            ComposerAction.STOP -> StopGlyph(
                                size = 16.dp,
                                color = MaterialTheme.colorScheme.onError,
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
        shape = RoundedCornerShape(topStart = 26.dp, topEnd = 26.dp),
        dragHandle = null,
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(start = 20.dp, end = 20.dp, top = 20.dp, bottom = 30.dp)
                .navigationBarsPadding()
                .testTag("function_sheet"),
        ) {
            // Four-column grid: Tasks, Documents, Settings, then an empty fourth cell.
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
                Spacer(
                    Modifier
                        .weight(1f)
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
    Column(
        modifier = modifier
            .heightIn(min = 88.dp)
            .clip(RoundedCornerShape(16.dp))
            .clickable(role = Role.Button, onClick = onClick)
            .padding(vertical = 6.dp)
            .testTag(tag),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.Top,
    ) {
        Box(contentAlignment = Alignment.TopEnd) {
            CraftFunctionIcon(item = item)
            if (badgeCount > 0) {
                val badgeDescription = stringResource(R.string.function_badge_description, badgeCount)
                Box(
                    modifier = Modifier
                        .offset(x = 8.dp, y = (-6).dp)
                        .clip(CircleShape)
                        .background(MaterialTheme.colorScheme.error)
                        .semantics { contentDescription = badgeDescription }
                        .padding(horizontal = 5.dp, vertical = 1.dp)
                        .testTag("function_badge_tasks"),
                    contentAlignment = Alignment.Center,
                ) {
                    Text(
                        text = badgeCount.toString(),
                        style = MaterialTheme.typography.labelSmall,
                        fontSize = 10.sp,
                        fontWeight = FontWeight.Bold,
                        color = MaterialTheme.colorScheme.onError,
                    )
                }
            }
        }
        Spacer(Modifier.height(8.dp))
        Text(
            text = label,
            style = MaterialTheme.typography.bodySmall,
            fontSize = 12.sp,
            color = MaterialTheme.colorScheme.onSurface,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
    }
}
