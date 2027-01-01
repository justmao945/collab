package app.collab.ui

import androidx.compose.animation.core.animateDpAsState
import androidx.compose.foundation.background
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import app.collab.AppRoute
import app.collab.CollabUiState
import app.collab.CollabViewModel
import app.collab.FunctionItem
import app.collab.R
import app.collab.UiLogic
import dev.chrisbanes.haze.HazeState
import dev.chrisbanes.haze.haze

private const val TASKS_MODE_TASKS = "tasks"
private const val TASKS_MODE_SCHEDULES = "schedules"

@Composable
fun TasksScreen(
    state: CollabUiState,
    viewModel: CollabViewModel,
) {
    val currentWorkers = UiLogic.currentWorkers(state.workers)
    val historyWorkers = UiLogic.historyWorkers(state.workers)
    val pageCount = UiLogic.historyPageCount(historyWorkers)
    var historyPage by rememberSaveable { mutableIntStateOf(1) }
    var selectedMode by rememberSaveable { mutableStateOf(TASKS_MODE_TASKS) }
    val hazeState = remember { HazeState() }
    val currentPage = historyPage.coerceIn(1, pageCount)
    LaunchedEffect(pageCount) {
        if (historyPage != currentPage) historyPage = currentPage
    }
    val pageHistory = UiLogic.historyPage(historyWorkers, currentPage)
    val totalWorkers = currentWorkers.size + historyWorkers.size
    val noWorkers = currentWorkers.isEmpty() && historyWorkers.isEmpty()

    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(MaterialTheme.colorScheme.background)
            .testTag("tasks_screen"),
    ) {
        Box(
            modifier = Modifier
                .fillMaxSize()
                .haze(hazeState),
        ) {
            Column(modifier = Modifier.fillMaxSize()) {
                CollabBackBar(
                    title = stringResource(R.string.tasks_title),
                    onBack = { viewModel.back() },
                    actions = {
                        IconButton(
                            onClick = { viewModel.syncNow() },
                            modifier = Modifier
                                .size(48.dp)
                                .testTag("tasks_refresh"),
                        ) {
                            Icon(
                                imageVector = Icons.Default.Refresh,
                                contentDescription = stringResource(R.string.workers_refresh_description),
                                tint = MaterialTheme.colorScheme.onBackground,
                            )
                        }
                    },
                )
                Box(
                    modifier = Modifier
                        .weight(1f)
                        .fillMaxWidth(),
                ) {
                    LazyColumn(
                        modifier = Modifier
                            .align(Alignment.TopCenter)
                            .widthIn(max = 720.dp)
                            .fillMaxSize()
                            .bottomBarAndImePadding()
                            .testTag("tasks_list"),
                        contentPadding = PaddingValues(
                            start = 16.dp,
                            end = 16.dp,
                            top = 10.dp,
                            bottom = 80.dp,
                        ),
                        verticalArrangement = Arrangement.spacedBy(10.dp),
                    ) {
                        if (selectedMode == TASKS_MODE_SCHEDULES) {
                            item(key = "schedules") {
                                SchedulesSection(state.schedules)
                            }
                        } else {
                            if (state.pairedNodes.isEmpty()) {
                                item(key = "workers_unpaired") {
                                    BannerMessage(
                                        text = stringResource(R.string.worker_unpaired_hint),
                                        isError = false,
                                    )
                                }
                            }
                            if (noWorkers) {
                                item(key = "tasks_empty") { TasksEmptyState() }
                            } else {
                                if (currentWorkers.isNotEmpty()) {
                                    item(key = "current_header") {
                                        TaskSectionHeader(
                                            title = stringResource(R.string.tasks_current_section_title),
                                            count = currentWorkers.size,
                                        )
                                    }
                                    items(
                                        items = currentWorkers,
                                        key = { "worker:${it.id}" },
                                    ) { worker ->
                                        val nodeId = state.workerNodeId(worker.id)
                                        WorkerCard(
                                            worker = worker,
                                            nodeLabel = state.nodeLabel(nodeId),
                                            onOpen = {
                                                viewModel.navigate(
                                                    AppRoute.WorkerDetail(worker.id, nodeId),
                                                )
                                            },
                                        )
                                    }
                                }
                                if (historyWorkers.isNotEmpty()) {
                                    item(key = "history_header") {
                                        TaskSectionHeader(
                                            title = stringResource(R.string.tasks_history_section_title),
                                            count = historyWorkers.size,
                                        )
                                    }
                                    items(
                                        items = pageHistory,
                                        key = { "worker:${it.id}" },
                                    ) { worker ->
                                        val nodeId = state.workerNodeId(worker.id)
                                        WorkerCard(
                                            worker = worker,
                                            nodeLabel = state.nodeLabel(nodeId),
                                            onOpen = {
                                                viewModel.navigate(
                                                    AppRoute.WorkerDetail(worker.id, nodeId),
                                                )
                                            },
                                        )
                                    }
                                    if (pageCount > 1) {
                                        item(key = "history_pager") {
                                            TaskHistoryPager(
                                                page = currentPage,
                                                pageCount = pageCount,
                                                onPrev = {
                                                    historyPage = (currentPage - 1).coerceAtLeast(1)
                                                },
                                                onNext = {
                                                    historyPage = (currentPage + 1).coerceAtMost(pageCount)
                                                },
                                            )
                                        }
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }
        TasksModePill(
            selected = selectedMode,
            onSelect = { selectedMode = it },
            workerCount = totalWorkers,
            scheduleCount = state.schedules.size,
            hazeState = hazeState,
            modifier = Modifier
                .align(Alignment.BottomCenter)
                .navigationBarsPadding()
                .padding(start = 16.dp, end = 16.dp, bottom = 12.dp),
        )
    }
}

@Composable
private fun TasksModePill(
    selected: String,
    onSelect: (String) -> Unit,
    workerCount: Int,
    scheduleCount: Int,
    hazeState: HazeState,
    modifier: Modifier = Modifier,
) {
    BoxWithConstraints(
        modifier = modifier
            .widthIn(max = 360.dp)
            .fillMaxWidth()
            .testTag("tasks_mode_pill"),
    ) {
        val segmentWidth = (maxWidth - 8.dp) / 2
        val indicatorOffset by animateDpAsState(
            targetValue = if (selected == TASKS_MODE_TASKS) 0.dp else segmentWidth,
            label = "tasks_mode_indicator",
        )
        GlassCard(
            hazeState = hazeState,
            spec = GlassSpec.card(isSystemInDarkTheme()),
            shape = RoundedCornerShape(50),
            modifier = Modifier.fillMaxWidth(),
        ) {
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(4.dp)
                    .selectableGroup(),
            ) {
                Box(
                    modifier = Modifier
                        .offset(x = indicatorOffset)
                        .width(segmentWidth)
                        .height(48.dp)
                        .clip(RoundedCornerShape(50))
                        .background(MaterialTheme.colorScheme.primaryContainer),
                )
                Row(modifier = Modifier.fillMaxWidth()) {
                    ModeSegment(
                        label = stringResource(R.string.tasks_tab_tasks),
                        count = workerCount,
                        selected = selected == TASKS_MODE_TASKS,
                        onClick = { onSelect(TASKS_MODE_TASKS) },
                        tag = "tasks_mode_tasks",
                        modifier = Modifier.weight(1f),
                    )
                    ModeSegment(
                        label = stringResource(R.string.tasks_tab_schedules),
                        count = scheduleCount,
                        selected = selected == TASKS_MODE_SCHEDULES,
                        onClick = { onSelect(TASKS_MODE_SCHEDULES) },
                        tag = "tasks_mode_schedules",
                        modifier = Modifier.weight(1f),
                    )
                }
            }
        }
    }
}

@Composable
private fun ModeSegment(
    label: String,
    count: Int,
    selected: Boolean,
    onClick: () -> Unit,
    tag: String,
    modifier: Modifier = Modifier,
) {
    Row(
        modifier = modifier
            .heightIn(min = 48.dp)
            .testTag(tag)
            .selectable(selected = selected, role = Role.Tab, onClick = onClick)
            .padding(horizontal = 10.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(6.dp, Alignment.CenterHorizontally),
    ) {
        Text(
            text = label,
            style = MaterialTheme.typography.labelLarge,
            fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Normal,
            color = if (selected) {
                MaterialTheme.colorScheme.onPrimaryContainer
            } else {
                MaterialTheme.colorScheme.onSurfaceVariant
            },
            maxLines = 1,
        )
        Box(
            modifier = Modifier
                .heightIn(min = 20.dp)
                .clip(RoundedCornerShape(10.dp))
                .background(
                    if (selected) {
                        MaterialTheme.colorScheme.primary.copy(alpha = 0.14f)
                    } else {
                        MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.75f)
                    },
                )
                .padding(horizontal = 6.dp, vertical = 2.dp),
            contentAlignment = Alignment.Center,
        ) {
            Text(
                text = count.toString(),
                style = MaterialTheme.typography.labelSmall,
                fontSize = 10.5.sp,
                fontWeight = FontWeight.SemiBold,
                color = if (selected) {
                    MaterialTheme.colorScheme.primary
                } else {
                    MaterialTheme.colorScheme.onSurfaceVariant
                },
            )
        }
    }
}

@Composable
private fun TasksEmptyState() {
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .padding(top = 72.dp, start = 24.dp, end = 24.dp)
            .testTag("tasks_empty"),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        CraftFunctionIcon(item = FunctionItem.TASKS, size = 72.dp)
        Spacer(Modifier.size(17.dp))
        Text(
            text = stringResource(R.string.tasks_empty_title),
            style = MaterialTheme.typography.titleMedium,
            fontSize = 16.sp,
            fontWeight = FontWeight.SemiBold,
            color = MaterialTheme.colorScheme.onSurface,
            textAlign = TextAlign.Center,
        )
        Spacer(Modifier.size(7.dp))
        Text(
            text = stringResource(R.string.tasks_empty_hint),
            style = MaterialTheme.typography.bodySmall,
            fontSize = 12.5.sp,
            lineHeight = 20.sp,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            textAlign = TextAlign.Center,
            modifier = Modifier.widthIn(max = 280.dp),
        )
    }
}

@Composable
private fun TaskSectionHeader(title: String, count: Int) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(start = 4.dp, end = 4.dp, top = 14.dp, bottom = 0.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Text(
            text = title,
            style = MaterialTheme.typography.labelMedium,
            fontSize = 12.sp,
            fontWeight = FontWeight.SemiBold,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        Box(
            modifier = Modifier
                .heightIn(min = 20.dp)
                .clip(RoundedCornerShape(10.dp))
                .background(MaterialTheme.colorScheme.surfaceVariant)
                .padding(horizontal = 6.dp, vertical = 2.dp),
            contentAlignment = Alignment.Center,
        ) {
            Text(
                text = count.toString(),
                style = MaterialTheme.typography.labelSmall,
                fontSize = 10.5.sp,
                fontWeight = FontWeight.SemiBold,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}
