package app.collab.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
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
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import app.collab.AppRoute
import app.collab.CollabUiState
import app.collab.CollabViewModel
import app.collab.FunctionItem
import app.collab.R
import app.collab.UiLogic
import app.collab.db.TodoEntity
import app.collab.model.WorkerSummary
import kotlin.math.roundToInt

@Composable
fun TasksScreen(
    state: CollabUiState,
    viewModel: CollabViewModel,
) {
    val currentWorkers = UiLogic.currentWorkers(state.workers)
    val historyWorkers = UiLogic.historyWorkers(state.workers)
    val pageCount = UiLogic.historyPageCount(historyWorkers)
    var historyPage by rememberSaveable { mutableIntStateOf(1) }
    val currentPage = historyPage.coerceIn(1, pageCount)
    LaunchedEffect(pageCount) {
        if (historyPage != currentPage) historyPage = currentPage
    }
    val pageHistory = UiLogic.historyPage(historyWorkers, currentPage)
    val totallyEmpty = currentWorkers.isEmpty() && historyWorkers.isEmpty() &&
        state.todo.isEmpty() && state.schedules.isEmpty()

    Column(
        modifier = Modifier
            .fillMaxSize()
            .testTag("tasks_screen"),
    ) {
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
                contentPadding = PaddingValues(horizontal = 16.dp, vertical = 10.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                if (state.pairedNodes.isEmpty()) {
                    item(key = "workers_unpaired") {
                        BannerMessage(
                            text = stringResource(R.string.worker_unpaired_hint),
                            isError = false,
                        )
                    }
                }
                if (totallyEmpty) {
                    item(key = "tasks_empty") { TasksEmptyState() }
                } else {
                    item(key = "summary") {
                        TasksSummaryCard(
                            currentWorkers = currentWorkers,
                            historyWorkers = historyWorkers,
                            todos = state.todo,
                        )
                    }
                    if (state.todo.isNotEmpty()) {
                        item(key = "plan") { DirectorPlanCard(state.todo) }
                    }
                    if (state.schedules.isNotEmpty()) {
                        item(key = "schedules") {
                            SchedulesSection(
                                schedules = state.schedules,
                                onToggle = { id, enabled -> viewModel.setScheduleEnabled(id, enabled) },
                                onDelete = { id -> viewModel.deleteSchedule(id) },
                                onUpdateTime = { id, time -> viewModel.updateScheduleTime(id, time) },
                            )
                        }
                    }
                    if (currentWorkers.isNotEmpty()) {
                        item(key = "current_header") {
                            TaskSectionHeader(
                                title = stringResource(R.string.tasks_current_section_title),
                                count = currentWorkers.size,
                            )
                        }
                        items(items = currentWorkers, key = { "worker:${it.id}" }) { worker ->
                            val nodeId = state.workerNodeId(worker.id)
                            WorkerCard(
                                worker = worker,
                                nodeLabel = state.nodeLabel(nodeId),
                                onOpen = { viewModel.navigate(AppRoute.WorkerDetail(worker.id, nodeId)) },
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
                        items(items = pageHistory, key = { "worker:${it.id}" }) { worker ->
                            val nodeId = state.workerNodeId(worker.id)
                            WorkerCard(
                                worker = worker,
                                nodeLabel = state.nodeLabel(nodeId),
                                onOpen = { viewModel.navigate(AppRoute.WorkerDetail(worker.id, nodeId)) },
                            )
                        }
                        if (pageCount > 1) {
                            item(key = "history_pager") {
                                TaskHistoryPager(
                                    page = currentPage,
                                    pageCount = pageCount,
                                    onPrev = { historyPage = (currentPage - 1).coerceAtLeast(1) },
                                    onNext = { historyPage = (currentPage + 1).coerceAtMost(pageCount) },
                                )
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun TasksEmptyState() {
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .padding(top = 72.dp, start = 24.dp, end = 24.dp),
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
private fun TasksSummaryCard(
    currentWorkers: List<WorkerSummary>,
    historyWorkers: List<WorkerSummary>,
    todos: List<TodoEntity>,
) {
    val active = currentWorkers.size
    val queued = currentWorkers.count { it.status == "queued" }
    val done = todos.count { it.done }
    val total = todos.size
    val percent = if (total > 0) (done * 100f / total).roundToInt() else null
    val details = buildList {
        if (total > 0) add(stringResource(R.string.tasks_summary_todo, done, total))
        if (historyWorkers.isNotEmpty()) add(stringResource(R.string.tasks_summary_completed, historyWorkers.size))
        if (queued > 0) add(stringResource(R.string.tasks_summary_queued, queued))
    }
    val primary = MaterialTheme.colorScheme.primary
    val surface = MaterialTheme.colorScheme.surface
    Box(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(26.dp))
            .background(Brush.linearGradient(listOf(primary.copy(alpha = 0.10f), surface)))
            .border(1.dp, LocalCollabColors.current.cardBorder, RoundedCornerShape(26.dp))
            .testTag("tasks_summary")
            .padding(horizontal = 18.dp, vertical = 17.dp),
    ) {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(15.dp),
        ) {
            SummaryRing(percent = percent, active = active > 0)
            Column(
                modifier = Modifier.weight(1f),
                verticalArrangement = Arrangement.spacedBy(3.dp),
            ) {
                Text(
                    text = stringResource(R.string.tasks_summary_eyebrow),
                    style = MaterialTheme.typography.labelSmall,
                    fontSize = 11.sp,
                    fontWeight = FontWeight.SemiBold,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                Text(
                    text = if (active > 0) {
                        stringResource(R.string.tasks_summary_active, active)
                    } else {
                        stringResource(R.string.tasks_summary_all_done)
                    },
                    style = MaterialTheme.typography.titleMedium,
                    fontSize = 17.sp,
                    fontWeight = FontWeight.SemiBold,
                    color = MaterialTheme.colorScheme.onSurface,
                )
                if (details.isNotEmpty()) {
                    Text(
                        text = details.joinToString(" · "),
                        style = MaterialTheme.typography.bodySmall,
                        fontSize = 11.5.sp,
                        lineHeight = 17.sp,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
        }
    }
}

@Composable
private fun DirectorPlanCard(todos: List<TodoEntity>) {
    val done = todos.count { it.done }
    QuietCard(
        modifier = Modifier.testTag("director_plan_card"),
        shape = RoundedCornerShape(16.dp),
    ) {
        Column {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 14.dp, vertical = 12.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                PlanGlyph(color = MaterialTheme.colorScheme.primary, modifier = Modifier.size(16.dp))
                Text(
                    text = stringResource(R.string.todo_section_title),
                    style = MaterialTheme.typography.titleSmall,
                    fontSize = 12.5.sp,
                    fontWeight = FontWeight.SemiBold,
                    color = MaterialTheme.colorScheme.primary,
                    modifier = Modifier.weight(1f),
                )
                Text(
                    text = "$done/${todos.size}",
                    style = MaterialTheme.typography.labelSmall,
                    fontSize = 11.sp,
                    fontWeight = FontWeight.SemiBold,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            Hairline()
            Column(modifier = Modifier.padding(horizontal = 14.dp, vertical = 6.dp)) {
                todos.forEach { todo ->
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(vertical = 7.dp)
                            .testTag("todo_item_${todo.id}"),
                        verticalAlignment = Alignment.Top,
                    ) {
                        PlanStateMark(
                            done = todo.done,
                            modifier = Modifier
                                .padding(top = 1.dp)
                                .size(17.dp),
                        )
                        Spacer(Modifier.width(9.dp))
                        Text(
                            text = todo.text,
                            style = MaterialTheme.typography.bodySmall,
                            fontSize = 12.5.sp,
                            lineHeight = 19.sp,
                            color = if (todo.done) {
                                MaterialTheme.colorScheme.onSurfaceVariant
                            } else {
                                MaterialTheme.colorScheme.onSurface
                            },
                            textDecoration = if (todo.done) TextDecoration.LineThrough else null,
                        )
                    }
                }
            }
        }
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
                .clip(CircleShape)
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
