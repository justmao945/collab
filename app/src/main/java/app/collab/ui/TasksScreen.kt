package app.collab.ui

import androidx.compose.foundation.BorderStroke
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
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.MoreVert
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Checkbox
import androidx.compose.material3.CheckboxDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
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
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextDecoration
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
    val workers = UiLogic.orderWorkers(state.workers)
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
                item(key = "todo_header") {
                    SectionTitle(stringResource(R.string.todo_section_title))
                }
                item(key = "todo_add") {
                    TodoAddRow(onAdd = viewModel::addTodo)
                }
                item(key = "todo_list") {
                    QuietCard {
                        if (state.todo.isEmpty()) {
                            Text(
                                text = stringResource(R.string.todo_empty),
                                style = MaterialTheme.typography.bodyMedium,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                modifier = Modifier.padding(horizontal = 14.dp, vertical = 14.dp),
                            )
                        } else {
                            Column {
                                state.todo.forEachIndexed { index, todo ->
                                    if (index > 0) {
                                        Hairline(Modifier.padding(horizontal = 12.dp))
                                    }
                                    TodoRow(
                                        todo = todo,
                                        onToggle = { checked ->
                                            viewModel.updateTodo(todo.id, done = checked)
                                        },
                                        onDelete = { viewModel.deleteTodo(todo.id) },
                                    )
                                }
                            }
                        }
                    }
                }
                item(key = "workers_header") {
                    Spacer(Modifier.height(2.dp))
                    SectionTitle(stringResource(R.string.workers_section_title))
                }
                if (state.pairedServer == null) {
                    item(key = "workers_unpaired") {
                        BannerMessage(
                            text = stringResource(R.string.worker_unpaired_hint),
                            isError = false,
                        )
                    }
                }
                if (workers.isEmpty()) {
                    item(key = "workers_empty") {
                        Text(
                            text = stringResource(R.string.workers_empty),
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.padding(horizontal = 6.dp, vertical = 2.dp),
                        )
                    }
                } else {
                    items(items = workers, key = { "worker:${it.id}" }) { worker ->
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

@Composable
private fun TodoAddRow(onAdd: (String) -> Unit) {
    var input by rememberSaveable { mutableStateOf("") }
    Row(
        modifier = Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        OutlinedTextField(
            value = input,
            onValueChange = { input = it },
            modifier = Modifier
                .weight(1f)
                .testTag("todo_add_input"),
            singleLine = true,
            placeholder = {
                Text(
                    text = stringResource(R.string.todo_add_hint),
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            },
            shape = CollabFieldShape,
            colors = collabTextFieldColors(),
        )
        Spacer(Modifier.width(8.dp))
        val enabled = input.isNotBlank()
        Box(
            modifier = Modifier
                .size(48.dp)
                .clip(CircleShape)
                .background(
                    if (enabled) {
                        MaterialTheme.colorScheme.primary
                    } else {
                        MaterialTheme.colorScheme.surfaceVariant
                    },
                ),
            contentAlignment = Alignment.Center,
        ) {
            val description = stringResource(R.string.todo_add_action)
            IconButton(
                onClick = {
                    val text = input.trim()
                    if (text.isNotEmpty()) {
                        onAdd(text)
                        input = ""
                    }
                },
                enabled = enabled,
                modifier = Modifier
                    .size(48.dp)
                    .testTag("todo_add_button")
                    .semantics { contentDescription = description },
            ) {
                Icon(
                    imageVector = Icons.Default.Add,
                    contentDescription = null,
                    tint = if (enabled) {
                        MaterialTheme.colorScheme.onPrimary
                    } else {
                        MaterialTheme.colorScheme.onSurfaceVariant
                    },
                    modifier = Modifier.size(21.dp),
                )
            }
        }
    }
}

@Composable
private fun TodoRow(
    todo: TodoEntity,
    onToggle: (Boolean) -> Unit,
    onDelete: () -> Unit,
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .heightIn(min = 54.dp)
            .padding(start = 6.dp, end = 2.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        val toggleDescription = stringResource(R.string.todo_toggle_description, todo.text)
        Checkbox(
            checked = todo.done,
            onCheckedChange = onToggle,
            modifier = Modifier.semantics { contentDescription = toggleDescription },
            colors = CheckboxDefaults.colors(
                checkedColor = MaterialTheme.colorScheme.primary,
                uncheckedColor = MaterialTheme.colorScheme.outline,
                checkmarkColor = MaterialTheme.colorScheme.onPrimary,
            ),
        )
        Text(
            text = todo.text,
            style = MaterialTheme.typography.bodyMedium,
            lineHeight = 21.sp,
            color = if (todo.done) {
                MaterialTheme.colorScheme.onSurfaceVariant
            } else {
                MaterialTheme.colorScheme.onSurface
            },
            textDecoration = if (todo.done) TextDecoration.LineThrough else null,
            modifier = Modifier
                .weight(1f)
                .padding(vertical = 8.dp),
            maxLines = 4,
            overflow = TextOverflow.Ellipsis,
        )
        val deleteDescription = stringResource(R.string.todo_delete_description, todo.text)
        IconButton(
            onClick = onDelete,
            modifier = Modifier
                .size(48.dp)
                .semantics { contentDescription = deleteDescription },
        ) {
            Icon(
                imageVector = Icons.Default.Delete,
                contentDescription = null,
                tint = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.size(19.dp),
            )
        }
    }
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
    QuietCard(
        modifier = Modifier
            .testTag("worker_card_${worker.id}"),
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .heightIn(min = 64.dp)
                .testTag("worker_card_open_${worker.id}")
                .clickable(role = Role.Button, onClick = onOpen)
                .padding(horizontal = 14.dp, vertical = 12.dp),
            verticalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    text = worker.name.ifBlank {
                        worker.brief.lineSequence().firstOrNull().orEmpty().ifBlank { worker.id }
                    },
                    style = MaterialTheme.typography.titleSmall,
                    fontWeight = FontWeight.SemiBold,
                    color = MaterialTheme.colorScheme.onSurface,
                    modifier = Modifier.weight(1f),
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                )
                Spacer(Modifier.width(8.dp))
                StatusDot(color = statusColor, size = 7.dp)
                Spacer(Modifier.width(6.dp))
                Text(
                    text = workerStatusLabel(worker.status),
                    style = MaterialTheme.typography.labelMedium,
                    color = statusColor,
                    maxLines = 1,
                )
            }
            WorkerInfoLine(stringResource(R.string.worker_model_label, modelEffort))
            WorkerInfoLine(stringResource(R.string.worker_project_label, projectName))
            // One-line activity/result summary; steering and full details live on WorkerDetail.
            val error = worker.error?.takeIf { it.isNotBlank() }
            val result = worker.result?.takeIf { it.isNotBlank() }
            val activity = worker.currentActivity.ifBlank { stringResource(R.string.worker_none) }
            val summary = when {
                error != null -> stringResource(R.string.worker_error_label, error)
                result != null -> stringResource(R.string.worker_result_label, result)
                else -> stringResource(R.string.worker_activity_label, activity)
            }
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
                        .fillMaxSize(),
                    contentPadding = PaddingValues(horizontal = 16.dp, vertical = 10.dp),
                    verticalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    item(key = "header") {
                        QuietCard {
                            Column(
                                modifier = Modifier.padding(16.dp),
                                verticalArrangement = Arrangement.spacedBy(5.dp),
                            ) {
                                Text(
                                    text = worker.name.ifBlank { worker.id },
                                    style = MaterialTheme.typography.titleMedium,
                                    fontWeight = FontWeight.SemiBold,
                                    color = MaterialTheme.colorScheme.onSurface,
                                    maxLines = 3,
                                    overflow = TextOverflow.Ellipsis,
                                )
                                Row(verticalAlignment = Alignment.CenterVertically) {
                                    StatusDot(color = statusColor, size = 7.dp)
                                    Spacer(Modifier.width(7.dp))
                                    WorkerInfoLine(
                                        text = stringResource(
                                            R.string.worker_status_label,
                                            workerStatusLabel(worker.status),
                                        ),
                                        maxLines = 4,
                                        color = statusColor,
                                    )
                                }
                                WorkerInfoLine(stringResource(R.string.worker_model_label, modelEffort))
                                WorkerInfoLine(stringResource(R.string.worker_project_label, projectName))
                                WorkerInfoLine(stringResource(R.string.worker_profile_label, profileName))
                                WorkerInfoLine(
                                    stringResource(
                                        R.string.worker_activity_label,
                                        worker.currentActivity.ifBlank {
                                            stringResource(R.string.worker_none)
                                        },
                                    ),
                                    maxLines = 4,
                                )
                                WorkerInfoLine(stringResource(R.string.worker_turn_label, worker.turn))
                            }
                        }
                    }
                    if (worker.brief.isNotBlank()) {
                        item(key = "brief") {
                            QuietCard {
                                Box(Modifier.padding(horizontal = 14.dp, vertical = 12.dp)) {
                                    WorkerInfoLine(
                                        text = stringResource(R.string.worker_brief_label, worker.brief),
                                        maxLines = 16,
                                        color = MaterialTheme.colorScheme.onSurface,
                                    )
                                }
                            }
                        }
                    }
                    worker.result?.takeIf { it.isNotBlank() }?.let { result ->
                        item(key = "result") {
                            QuietCard {
                                Box(Modifier.padding(horizontal = 14.dp, vertical = 12.dp)) {
                                    WorkerInfoLine(
                                        text = stringResource(R.string.worker_result_label, result),
                                        maxLines = 16,
                                        color = MaterialTheme.colorScheme.onSurface,
                                    )
                                }
                            }
                        }
                    }
                    worker.error?.takeIf { it.isNotBlank() }?.let { error ->
                        item(key = "error") {
                            BannerMessage(
                                text = stringResource(R.string.worker_error_label, error),
                                isError = true,
                            )
                        }
                    }
                    if (worker.changedPaths.isNotEmpty()) {
                        item(key = "changed_paths") {
                            QuietCard {
                                Box(Modifier.padding(horizontal = 14.dp, vertical = 12.dp)) {
                                    WorkerInfoLine(
                                        text = stringResource(
                                            R.string.worker_changed_paths_label,
                                            worker.changedPaths.joinToString("\n"),
                                        ),
                                        maxLines = 12,
                                    )
                                }
                            }
                        }
                    }
                    if (worker.testEvidence.isNotEmpty()) {
                        item(key = "test_evidence") {
                            QuietCard {
                                Box(Modifier.padding(horizontal = 14.dp, vertical = 12.dp)) {
                                    WorkerInfoLine(
                                        text = stringResource(
                                            R.string.worker_test_evidence_label,
                                            worker.testEvidence.joinToString("\n"),
                                        ),
                                        maxLines = 12,
                                    )
                                }
                            }
                        }
                    }
                    if (worker.createdAt > 0 || worker.updatedAt > 0) {
                        item(key = "timestamps") {
                            Column(
                                modifier = Modifier.padding(horizontal = 6.dp, vertical = 2.dp),
                                verticalArrangement = Arrangement.spacedBy(2.dp),
                            ) {
                                if (worker.createdAt > 0) {
                                    WorkerInfoLine(
                                        stringResource(
                                            R.string.worker_created_label,
                                            formatTime(worker.createdAt),
                                        ),
                                    )
                                }
                                if (worker.updatedAt > 0) {
                                    WorkerInfoLine(
                                        stringResource(
                                            R.string.worker_updated_label,
                                            formatTime(worker.updatedAt),
                                        ),
                                    )
                                }
                            }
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
                    if (state.pairedServer == null) {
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

private fun formatTime(epochMs: Long): String {
    return runCatching {
        DateFormat.getDateTimeInstance(DateFormat.MEDIUM, DateFormat.SHORT).format(Date(epochMs))
    }.getOrDefault(epochMs.toString())
}
