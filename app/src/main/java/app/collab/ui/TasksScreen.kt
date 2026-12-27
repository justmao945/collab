package app.collab.ui

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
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
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.MoreVert
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import app.collab.AppRoute
import app.collab.CollabUiState
import app.collab.CollabViewModel
import app.collab.R
import app.collab.UiLogic
import app.collab.db.TodoEntity
import app.collab.model.WorkerSnapshot
import java.text.DateFormat
import java.util.Date

@Composable
fun TasksScreen(
    state: CollabUiState,
    viewModel: CollabViewModel,
) {
    val currentWorkers = UiLogic.currentWorkers(state.workers)
    val historyWorkers = UiLogic.historyWorkers(state.workers)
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
                if (state.todo.isNotEmpty()) {
                    item(key = "plan") {
                        DirectorPlanCard(state.todo)
                    }
                }
                if (state.pairedNode == null) {
                    item(key = "workers_unpaired") {
                        BannerMessage(
                            text = stringResource(R.string.worker_unpaired_hint),
                            isError = false,
                        )
                    }
                }
                item(key = "current_header") {
                    TaskSectionHeader(
                        title = stringResource(R.string.tasks_current_section_title),
                        count = currentWorkers.size,
                    )
                }
                if (currentWorkers.isEmpty()) {
                    item(key = "current_empty") {
                        TaskEmptyLine(stringResource(R.string.tasks_no_active))
                    }
                } else {
                    items(items = currentWorkers, key = { "worker:${it.id}" }) { worker ->
                        WorkerCard(
                            worker = worker,
                            state = state,
                            onOpen = { viewModel.navigate(AppRoute.WorkerDetail(worker.id)) },
                        )
                    }
                }
                item(key = "history_header") {
                    TaskSectionHeader(
                        title = stringResource(R.string.tasks_history_section_title),
                        count = historyWorkers.size,
                    )
                }
                if (historyWorkers.isEmpty()) {
                    item(key = "history_empty") {
                        TaskEmptyLine(stringResource(R.string.tasks_no_history))
                    }
                } else {
                    items(items = historyWorkers, key = { "worker:${it.id}" }) { worker ->
                        WorkerCard(
                            worker = worker,
                            state = state,
                            onOpen = { viewModel.navigate(AppRoute.WorkerDetail(worker.id)) },
                        )
                    }
                }
                item(key = "profiles_link") {
                    TextButton(
                        onClick = { viewModel.navigate(AppRoute.ChildAgents) },
                        modifier = Modifier
                            .heightIn(min = 48.dp)
                            .testTag("tasks_profiles_link"),
                        contentPadding = PaddingValues(horizontal = 6.dp, vertical = 0.dp),
                    ) {
                        Text(
                            text = stringResource(R.string.worker_profile_link),
                            style = MaterialTheme.typography.labelLarge,
                            color = MaterialTheme.colorScheme.primary,
                            fontWeight = FontWeight.Medium,
                        )
                    }
                }
            }
        }
    }
}

/** Read-only task plan shared by the Director; progress is changed only by the model's todo tool. */
@Composable
private fun DirectorPlanCard(todos: List<TodoEntity>) {
    val done = todos.count { it.done }
    QuietCard(
        modifier = Modifier.testTag("director_plan_card"),
    ) {
        Column {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 15.dp, vertical = 11.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                PlanGlyph(
                    color = MaterialTheme.colorScheme.primary,
                    modifier = Modifier.size(16.dp),
                )
                Spacer(Modifier.width(8.dp))
                Text(
                    text = stringResource(R.string.todo_section_title),
                    style = MaterialTheme.typography.titleSmall,
                    fontSize = 13.sp,
                    fontWeight = FontWeight.SemiBold,
                    color = MaterialTheme.colorScheme.primary,
                    modifier = Modifier.weight(1f),
                )
                Text(
                    text = "$done/${todos.size}",
                    style = MaterialTheme.typography.labelSmall,
                    fontSize = 11.5.sp,
                    fontWeight = FontWeight.SemiBold,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            Hairline()
            Column(
                modifier = Modifier.padding(horizontal = 15.dp, vertical = 7.dp),
                verticalArrangement = Arrangement.spacedBy(2.dp),
            ) {
                todos.forEach { todo ->
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(vertical = 4.dp)
                            .testTag("todo_item_${todo.id}"),
                        verticalAlignment = Alignment.Top,
                    ) {
                        PlanStateMark(
                            done = todo.done,
                            modifier = Modifier
                                .padding(top = 1.dp)
                                .size(16.dp),
                        )
                        Spacer(Modifier.width(8.dp))
                        Text(
                            text = todo.text,
                            style = MaterialTheme.typography.bodySmall,
                            fontSize = 13.sp,
                            lineHeight = 19.sp,
                            color = if (todo.done) {
                                MaterialTheme.colorScheme.onSurfaceVariant
                            } else {
                                MaterialTheme.colorScheme.onSurface
                            },
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun PlanGlyph(
    color: Color,
    modifier: Modifier = Modifier,
) {
    Canvas(modifier = modifier) {
        val stroke = size.width * 0.1f
        for (index in 0 until 3) {
            val y = size.height * (0.24f + index * 0.26f)
            drawCircle(
                color = color,
                radius = stroke * 0.7f,
                center = Offset(size.width * 0.14f, y),
            )
            drawLine(
                color = color,
                start = Offset(size.width * 0.34f, y),
                end = Offset(size.width * 0.9f, y),
                strokeWidth = stroke,
                cap = StrokeCap.Round,
            )
        }
    }
}

@Composable
private fun PlanStateMark(
    done: Boolean,
    modifier: Modifier = Modifier,
) {
    val color = if (done) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.outline
    Canvas(modifier = modifier) {
        val w = size.width
        val h = size.height
        if (done) {
            drawCircle(color = color.copy(alpha = 0.16f), radius = size.minDimension / 2f)
            val stroke = w * 0.11f
            drawLine(
                color = color,
                start = Offset(w * 0.27f, h * 0.52f),
                end = Offset(w * 0.45f, h * 0.69f),
                strokeWidth = stroke,
                cap = StrokeCap.Round,
            )
            drawLine(
                color = color,
                start = Offset(w * 0.45f, h * 0.69f),
                end = Offset(w * 0.75f, h * 0.34f),
                strokeWidth = stroke,
                cap = StrokeCap.Round,
            )
        } else {
            drawCircle(
                color = color.copy(alpha = 0.75f),
                radius = size.minDimension * 0.32f,
                style = Stroke(width = w * 0.1f),
            )
            drawCircle(
                color = color.copy(alpha = 0.75f),
                radius = size.minDimension * 0.09f,
            )
        }
    }
}

@Composable
private fun TaskSectionHeader(
    title: String,
    count: Int,
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(start = 6.dp, end = 6.dp, top = 4.dp, bottom = 0.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(
            text = title,
            style = MaterialTheme.typography.labelMedium,
            fontSize = 13.sp,
            fontWeight = FontWeight.SemiBold,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.weight(1f),
        )
        Text(
            text = count.toString(),
            style = MaterialTheme.typography.labelSmall,
            fontSize = 11.5.sp,
            fontWeight = FontWeight.SemiBold,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
}

@Composable
private fun TaskEmptyLine(text: String) {
    Text(
        text = text,
        style = MaterialTheme.typography.bodySmall,
        fontSize = 13.sp,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
        modifier = Modifier.padding(horizontal = 6.dp, vertical = 2.dp),
    )
}

@Composable
private fun WorkerCard(
    worker: WorkerSnapshot,
    state: CollabUiState,
    onOpen: () -> Unit,
) {
    val projectName = state.projects.firstOrNull { it.id == worker.projectId }?.name ?: worker.projectId
    val modelEffort = UiLogic.modelEffortText(
        modelAlias = worker.modelAlias,
        modelName = worker.modelName,
        effort = worker.effort,
        models = state.models,
        defaultEffortLabel = stringResource(R.string.effort_default),
    )
    val statusColor = workerStatusColor(worker.status)
    val running = worker.status == "running"
    val shape = RoundedCornerShape(22.dp)
    val title = worker.name.ifBlank {
        worker.brief.lineSequence().firstOrNull().orEmpty().ifBlank { worker.id }
    }
    val error = worker.error?.takeIf { it.isNotBlank() }
    val result = worker.result?.takeIf { it.isNotBlank() }
    val activity = worker.currentActivity.ifBlank { stringResource(R.string.worker_none) }
    val summary = when {
        error != null -> stringResource(R.string.worker_error_label, error)
        result != null -> stringResource(R.string.worker_result_label, result)
        else -> stringResource(R.string.worker_activity_label, activity)
    }
    Box(
        modifier = Modifier
            .fillMaxWidth()
            .clip(shape)
            .background(
                if (running) {
                    Brush.linearGradient(
                        listOf(
                            statusColor.copy(alpha = 0.11f),
                            MaterialTheme.colorScheme.surface,
                        ),
                    )
                } else {
                    SolidColor(MaterialTheme.colorScheme.surface)
                },
            )
            .border(
                width = 1.dp,
                color = if (running) {
                    statusColor.copy(alpha = 0.34f)
                } else {
                    LocalCollabColors.current.cardBorder
                },
                shape = shape,
            )
            .testTag("worker_card_${worker.id}"),
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .heightIn(min = 64.dp)
                .testTag("worker_card_open_${worker.id}")
                .clickable(role = Role.Button, onClick = onOpen)
                .padding(horizontal = 14.dp, vertical = 13.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            WorkerGlyph(status = worker.status, size = 46.dp)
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
                        fontSize = 15.sp,
                        fontWeight = FontWeight.SemiBold,
                        color = MaterialTheme.colorScheme.onSurface,
                        modifier = Modifier.weight(1f),
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    WorkerStatusPill(status = worker.status)
                }
                WorkerInfoLine(
                    text = stringResource(R.string.worker_model_label, modelEffort),
                    maxLines = 1,
                )
                WorkerInfoLine(
                    text = stringResource(R.string.worker_project_label, projectName),
                    maxLines = 1,
                )
                WorkerInfoLine(
                    text = summary,
                    maxLines = 1,
                    color = if (error != null) {
                        MaterialTheme.colorScheme.error
                    } else {
                        MaterialTheme.colorScheme.onSurfaceVariant
                    },
                )
            }
            Icon(
                painter = androidx.compose.ui.res.painterResource(R.drawable.ic_chevron_right),
                contentDescription = null,
                tint = LocalCollabColors.current.chevron,
                modifier = Modifier.size(18.dp),
            )
        }
    }
}

@Composable
private fun WorkerInfoLine(
    text: String,
    maxLines: Int = 2,
    color: androidx.compose.ui.graphics.Color = MaterialTheme.colorScheme.onSurfaceVariant,
) {
    Text(
        text = text,
        style = MaterialTheme.typography.bodySmall,
        lineHeight = 19.sp,
        color = color,
        maxLines = maxLines,
        overflow = TextOverflow.Ellipsis,
    )
}

@Composable
fun WorkerDetailScreen(
    workerId: String,
    state: CollabUiState,
    viewModel: CollabViewModel,
    onBottomBarHeightChanged: (Int) -> Unit = {},
) {
    val worker = state.worker(workerId)
    var steerInput by rememberSaveable(workerId) { mutableStateOf("") }
    var showAbortConfirm by rememberSaveable { mutableStateOf(false) }
    var overflowOpen by remember { mutableStateOf(false) }
    Column(
        modifier = Modifier
            .fillMaxSize()
            .testTag("worker_detail_screen"),
    ) {
        CollabBackBar(
            title = stringResource(R.string.worker_detail_title),
            onBack = { viewModel.back() },
            actions = {
                Box {
                    IconButton(
                        onClick = { overflowOpen = true },
                        modifier = Modifier
                            .size(48.dp)
                            .testTag("worker_overflow"),
                    ) {
                        Icon(
                            imageVector = Icons.Default.MoreVert,
                            contentDescription = stringResource(R.string.worker_overflow_description),
                            tint = MaterialTheme.colorScheme.onBackground,
                        )
                    }
                    DropdownMenu(
                        expanded = overflowOpen,
                        onDismissRequest = { overflowOpen = false },
                        containerColor = MaterialTheme.colorScheme.surface,
                        shape = RoundedCornerShape(14.dp),
                    ) {
                        DropdownMenuItem(
                            text = {
                                Text(
                                    text = stringResource(R.string.worker_abort_action),
                                    color = MaterialTheme.colorScheme.error,
                                )
                            },
                            onClick = {
                                overflowOpen = false
                                showAbortConfirm = true
                            },
                            modifier = Modifier.testTag("worker_abort_action"),
                        )
                    }
                }
            },
        )
        if (worker == null) {
            Box(
                modifier = Modifier.fillMaxSize(),
                contentAlignment = Alignment.Center,
            ) {
                Text(
                    text = stringResource(R.string.error_not_found),
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            return@Column
        }
        val projectName = state.projects.firstOrNull { it.id == worker.projectId }?.name ?: worker.projectId
        val profileName = state.profiles.firstOrNull { it.id == worker.profileId }?.name ?: worker.profileId
        val modelEffort = UiLogic.modelEffortText(
            modelAlias = worker.modelAlias,
            modelName = worker.modelName,
            effort = worker.effort,
            models = state.models,
            defaultEffortLabel = stringResource(R.string.effort_default),
        )
        val statusColor = workerStatusColor(worker.status)
        val running = worker.status == "running"
        val sendSteer = {
            val message = steerInput.trim()
            if (message.isNotEmpty()) {
                viewModel.steerWorker(workerId, message) { success ->
                    if (success) steerInput = ""
                }
            }
        }
        Column(
            modifier = Modifier
                .fillMaxSize()
                .bottomBarAndImePadding(),
        ) {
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
                        .testTag("worker_detail_list"),
                    contentPadding = PaddingValues(horizontal = 16.dp, vertical = 10.dp),
                    verticalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    item(key = "hero") {
                        WorkerHeroCard(
                            worker = worker,
                            projectName = projectName,
                        )
                    }
                    item(key = "agent") {
                        WorkerAgentStatusCard(
                            worker = worker,
                            modelEffort = modelEffort,
                            projectName = projectName,
                            profileName = profileName,
                            running = running,
                            statusColor = statusColor,
                        )
                    }
                    worker.result?.takeIf { it.isNotBlank() }?.let { result ->
                        item(key = "result") {
                            DetailTextCard(
                                title = stringResource(R.string.worker_field_result),
                                value = result,
                                valueTag = "worker_detail_result",
                            )
                        }
                    }
                    if (worker.changedPaths.isNotEmpty()) {
                        item(key = "changed_paths") {
                            DetailListCard(
                                title = stringResource(R.string.worker_field_changed_paths),
                                items = worker.changedPaths,
                                cardTag = "worker_detail_changed_paths",
                            )
                        }
                    }
                    if (worker.testEvidence.isNotEmpty()) {
                        item(key = "test_evidence") {
                            DetailListCard(
                                title = stringResource(R.string.worker_field_test_evidence),
                                items = worker.testEvidence,
                                cardTag = "worker_detail_test_evidence",
                            )
                        }
                    }
                    item(key = "bottom_space") { Spacer(Modifier.height(4.dp)) }
                }
            }
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .onSizeChanged { onBottomBarHeightChanged(it.height) }
                    .padding(start = 12.dp, end = 12.dp, top = 4.dp, bottom = 10.dp),
                contentAlignment = Alignment.Center,
            ) {
                Column(
                    modifier = Modifier
                        .widthIn(max = 720.dp)
                        .fillMaxWidth(),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    if (state.pairedNode == null) {
                        BannerMessage(
                            text = stringResource(R.string.worker_unpaired_hint),
                            isError = false,
                        )
                    }
                    Surface(
                        modifier = Modifier.fillMaxWidth(),
                        shape = RoundedCornerShape(24.dp),
                        color = MaterialTheme.colorScheme.surface,
                        contentColor = MaterialTheme.colorScheme.onSurface,
                        border = BorderStroke(1.dp, LocalCollabColors.current.cardBorder),
                        tonalElevation = 0.dp,
                        shadowElevation = 6.dp,
                    ) {
                        Row(
                            modifier = Modifier.padding(start = 16.dp, end = 6.dp, top = 4.dp, bottom = 4.dp),
                            verticalAlignment = Alignment.Bottom,
                        ) {
                            BasicTextField(
                                value = steerInput,
                                onValueChange = { value ->
                                    steerInput = value
                                    viewModel.onSteerDraftChanged(workerId, value)
                                },
                                modifier = Modifier
                                    .weight(1f)
                                    .testTag("worker_detail_steer_input"),
                                textStyle = TextStyle(
                                    fontSize = 15.sp,
                                    lineHeight = 21.sp,
                                    color = MaterialTheme.colorScheme.onSurface,
                                ),
                                cursorBrush = SolidColor(MaterialTheme.colorScheme.primary),
                                maxLines = 4,
                                keyboardOptions = KeyboardOptions(
                                    imeAction = if (steerInput.isNotBlank()) {
                                        ImeAction.Send
                                    } else {
                                        ImeAction.Default
                                    },
                                ),
                                keyboardActions = KeyboardActions(
                                    onSend = { if (steerInput.isNotBlank()) sendSteer() },
                                ),
                                decorationBox = { innerTextField ->
                                    Box(
                                        modifier = Modifier
                                            .fillMaxWidth()
                                            .padding(vertical = 13.dp),
                                        contentAlignment = Alignment.CenterStart,
                                    ) {
                                        if (steerInput.isEmpty()) {
                                            Text(
                                                text = stringResource(R.string.worker_steer_hint),
                                                style = MaterialTheme.typography.bodyMedium,
                                                fontSize = 15.sp,
                                                color = MaterialTheme.colorScheme.onSurfaceVariant.copy(
                                                    alpha = 0.74f,
                                                ),
                                                maxLines = 1,
                                                overflow = TextOverflow.Ellipsis,
                                            )
                                        }
                                        innerTextField()
                                    }
                                },
                            )
                            Spacer(Modifier.width(8.dp))
                            CollabPrimaryButton(
                                text = stringResource(R.string.worker_steer_action),
                                onClick = sendSteer,
                                enabled = steerInput.isNotBlank(),
                                modifier = Modifier.testTag("worker_detail_steer_send"),
                            )
                        }
                    }
                }
            }
        }
    }

    if (showAbortConfirm) {
        AlertDialog(
            onDismissRequest = { showAbortConfirm = false },
            title = { Text(stringResource(R.string.worker_abort_confirm_title)) },
            text = { Text(stringResource(R.string.worker_abort_confirm_message)) },
            confirmButton = {
                TextButton(
                    onClick = {
                        showAbortConfirm = false
                        viewModel.abortWorker(workerId)
                    },
                    modifier = Modifier.testTag("worker_abort_confirm"),
                ) {
                    Text(
                        text = stringResource(R.string.worker_abort_confirm_action),
                        color = MaterialTheme.colorScheme.error,
                    )
                }
            },
            dismissButton = {
                TextButton(onClick = { showAbortConfirm = false }) {
                    Text(stringResource(R.string.action_cancel))
                }
            },
        )
    }
}

@Composable
private fun WorkerHeroCard(
    worker: WorkerSnapshot,
    projectName: String,
) {
    val statusColor = workerStatusColor(worker.status)
    val shape = RoundedCornerShape(22.dp)
    Box(
        modifier = Modifier
            .fillMaxWidth()
            .clip(shape)
            .background(
                Brush.linearGradient(
                    listOf(
                        statusColor.copy(alpha = 0.13f),
                        MaterialTheme.colorScheme.surface,
                    ),
                ),
            )
            .border(
                width = 1.dp,
                color = if (worker.status == "running") {
                    statusColor.copy(alpha = 0.34f)
                } else {
                    LocalCollabColors.current.cardBorder
                },
                shape = shape,
            )
            .padding(16.dp),
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(13.dp),
        ) {
            WorkerGlyph(status = worker.status, size = 52.dp)
            Column(
                modifier = Modifier.weight(1f),
                verticalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                Text(
                    text = worker.name.ifBlank { worker.id },
                    style = MaterialTheme.typography.headlineSmall,
                    fontSize = 18.sp,
                    lineHeight = 24.sp,
                    fontWeight = FontWeight.SemiBold,
                    color = MaterialTheme.colorScheme.onSurface,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                )
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    WorkerStatusPill(
                        status = worker.status,
                        modifier = Modifier.testTag("worker_detail_status"),
                    )
                    Text(
                        text = projectName,
                        style = MaterialTheme.typography.bodySmall,
                        fontSize = 12.sp,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }
        }
    }
}

@Composable
private fun WorkerAgentStatusCard(
    worker: WorkerSnapshot,
    modelEffort: String,
    projectName: String,
    profileName: String,
    running: Boolean,
    statusColor: Color,
) {
    val activity = worker.currentActivity.trim()
    val error = worker.error?.takeIf { it.isNotBlank() }
    QuietCard {
        Column(
            modifier = Modifier.padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(11.dp),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                Box(
                    modifier = Modifier
                        .size(34.dp)
                        .clip(RoundedCornerShape(11.dp))
                        .background(statusColor.copy(alpha = 0.14f)),
                    contentAlignment = Alignment.Center,
                ) {
                    Icon(
                        painter = androidx.compose.ui.res.painterResource(R.drawable.ic_children),
                        contentDescription = null,
                        tint = statusColor,
                        modifier = Modifier.size(19.dp),
                    )
                }
                Column(
                    modifier = Modifier.weight(1f),
                    verticalArrangement = Arrangement.spacedBy(2.dp),
                ) {
                    FieldLabel(stringResource(R.string.worker_role_subagent))
                }
                WorkerStatusPill(status = worker.status)
            }
            WorkerDetailField(
                label = stringResource(R.string.worker_field_model),
                value = modelEffort,
                valueTag = "worker_detail_model",
            )
            if (worker.brief.isNotBlank()) {
                WorkerDetailField(
                    label = stringResource(R.string.worker_field_task),
                    value = worker.brief,
                    valueTag = "worker_detail_brief",
                    maxLines = 8,
                )
            }
            if (activity.isNotEmpty()) {
                Column(verticalArrangement = Arrangement.spacedBy(3.dp)) {
                    FieldLabel(stringResource(R.string.worker_field_activity))
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        Text(
                            text = activity,
                            style = MaterialTheme.typography.bodyMedium,
                            fontSize = 13.sp,
                            lineHeight = 20.sp,
                            fontWeight = if (running) FontWeight.SemiBold else FontWeight.Normal,
                            color = if (running) statusColor else MaterialTheme.colorScheme.onSurface,
                            modifier = Modifier
                                .weight(1f, fill = false)
                                .testTag("worker_detail_activity"),
                            maxLines = 3,
                            overflow = TextOverflow.Ellipsis,
                        )
                        if (running) {
                            PulsingDots(color = statusColor)
                        }
                    }
                }
            } else if (worker.status == "queued") {
                Text(
                    text = stringResource(R.string.worker_queued_hint),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.testTag("worker_detail_activity"),
                )
            }
            if (error != null) {
                WorkerDetailField(
                    label = stringResource(R.string.worker_field_error),
                    value = error,
                    valueTag = "worker_detail_error",
                    color = MaterialTheme.colorScheme.error,
                    maxLines = 6,
                )
            }
            Hairline()
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                WorkerMetricCell(
                    label = stringResource(R.string.worker_field_turn),
                    value = worker.turn.toString(),
                    valueTag = "worker_detail_turn",
                    modifier = Modifier.weight(1f),
                )
                WorkerMetricCell(
                    label = stringResource(R.string.worker_field_project),
                    value = projectName,
                    valueTag = "worker_detail_project",
                    modifier = Modifier.weight(1f),
                )
            }
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                WorkerMetricCell(
                    label = stringResource(R.string.worker_field_profile),
                    value = profileName,
                    valueTag = "worker_detail_profile",
                    modifier = Modifier.weight(1f),
                )
                WorkerMetricCell(
                    label = stringResource(R.string.worker_field_updated),
                    value = if (worker.updatedAt > 0) formatTime(worker.updatedAt) else stringResource(R.string.worker_none),
                    valueTag = "worker_detail_updated",
                    modifier = Modifier.weight(1f),
                )
            }
            if (worker.createdAt > 0) {
                Text(
                    text = stringResource(R.string.worker_created_label, formatTime(worker.createdAt)),
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
    }
}

@Composable
private fun WorkerDetailField(
    label: String,
    value: String,
    valueTag: String? = null,
    maxLines: Int = Int.MAX_VALUE,
    color: Color = MaterialTheme.colorScheme.onSurface,
) {
    Column(verticalArrangement = Arrangement.spacedBy(3.dp)) {
        FieldLabel(label)
        Text(
            text = value,
            style = MaterialTheme.typography.bodyMedium,
            fontSize = 13.sp,
            lineHeight = 20.sp,
            color = color,
            maxLines = maxLines,
            overflow = TextOverflow.Ellipsis,
            modifier = if (valueTag != null) Modifier.testTag(valueTag) else Modifier,
        )
    }
}

@Composable
private fun WorkerMetricCell(
    label: String,
    value: String,
    modifier: Modifier = Modifier,
    valueTag: String? = null,
) {
    Column(
        modifier = modifier,
        verticalArrangement = Arrangement.spacedBy(2.dp),
    ) {
        FieldLabel(label)
        Text(
            text = value,
            style = MaterialTheme.typography.bodySmall,
            fontSize = 13.sp,
            lineHeight = 18.sp,
            fontWeight = FontWeight.SemiBold,
            color = MaterialTheme.colorScheme.onSurface,
            maxLines = 2,
            overflow = TextOverflow.Ellipsis,
            modifier = if (valueTag != null) Modifier.testTag(valueTag) else Modifier,
        )
    }
}

@Composable
private fun DetailTextCard(
    title: String,
    value: String,
    valueTag: String,
) {
    QuietCard {
        Column(
            modifier = Modifier.padding(horizontal = 16.dp, vertical = 14.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            FieldLabel(title)
            Text(
                text = value,
                style = MaterialTheme.typography.bodyMedium,
                fontSize = 14.sp,
                lineHeight = 21.sp,
                color = MaterialTheme.colorScheme.onSurface,
                modifier = Modifier.testTag(valueTag),
            )
        }
    }
}

@Composable
private fun DetailListCard(
    title: String,
    items: List<String>,
    cardTag: String,
) {
    QuietCard(modifier = Modifier.testTag(cardTag)) {
        Column(
            modifier = Modifier.padding(horizontal = 16.dp, vertical = 14.dp),
            verticalArrangement = Arrangement.spacedBy(7.dp),
        ) {
            FieldLabel(title)
            items.forEach { item ->
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.Top,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Box(
                        modifier = Modifier
                            .padding(top = 6.dp)
                            .size(4.dp)
                            .clip(RoundedCornerShape(2.dp))
                            .background(MaterialTheme.colorScheme.primary.copy(alpha = 0.65f)),
                    )
                    Text(
                        text = item,
                        style = MaterialTheme.typography.bodySmall,
                        fontSize = 12.5.sp,
                        lineHeight = 18.sp,
                        color = MaterialTheme.colorScheme.onSurface,
                    )
                }
            }
        }
    }
}

private fun formatTime(epochMs: Long): String {
    return runCatching {
        DateFormat.getDateTimeInstance(DateFormat.MEDIUM, DateFormat.SHORT).format(Date(epochMs))
    }.getOrDefault(epochMs.toString())
}
