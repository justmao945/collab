package app.collab.ui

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
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.Send
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.MoreVert
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Checkbox
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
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
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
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
                    modifier = Modifier.testTag("tasks_refresh"),
                ) {
                    Icon(
                        imageVector = Icons.Default.Refresh,
                        contentDescription = stringResource(R.string.workers_refresh_description),
                        tint = MaterialTheme.colorScheme.onBackground,
                    )
                }
            },
        )
        LazyColumn(
            modifier = Modifier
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
            if (state.todo.isEmpty()) {
                item(key = "todo_empty") {
                    Text(
                        text = stringResource(R.string.todo_empty),
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.padding(start = 4.dp, bottom = 4.dp),
                    )
                }
            } else {
                items(items = state.todo, key = { "todo:${it.id}" }) { todo ->
                    TodoRow(
                        todo = todo,
                        onToggle = { checked -> viewModel.updateTodo(todo.id, done = checked) },
                        onDelete = { viewModel.deleteTodo(todo.id) },
                    )
                }
            }
            item(key = "workers_header") {
                Spacer(Modifier.height(4.dp))
                SectionTitle(stringResource(R.string.workers_section_title))
            }
            if (state.pairedServer == null) {
                item(key = "workers_unpaired") {
                    Text(
                        text = stringResource(R.string.worker_unpaired_hint),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.padding(horizontal = 4.dp),
                    )
                }
            }
            if (workers.isEmpty()) {
                item(key = "workers_empty") {
                    Text(
                        text = stringResource(R.string.workers_empty),
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.padding(start = 4.dp),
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
                    modifier = Modifier.testTag("tasks_profiles_link"),
                ) {
                    Text(stringResource(R.string.worker_profile_link))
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
            placeholder = { Text(stringResource(R.string.todo_add_hint)) },
            shape = RoundedCornerShape(16.dp),
        )
        Spacer(Modifier.width(6.dp))
        IconButton(
            onClick = {
                val text = input.trim()
                if (text.isNotEmpty()) {
                    onAdd(text)
                    input = ""
                }
            },
            enabled = input.isNotBlank(),
            modifier = Modifier
                .size(48.dp)
                .testTag("todo_add_button"),
        ) {
            val description = stringResource(R.string.todo_add_action)
            Icon(
                imageVector = Icons.Default.Add,
                contentDescription = description,
                tint = MaterialTheme.colorScheme.primary,
            )
        }
    }
}

@Composable
private fun TodoRow(
    todo: TodoEntity,
    onToggle: (Boolean) -> Unit,
    onDelete: () -> Unit,
) {
    QuietCard {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(start = 4.dp, end = 4.dp, top = 2.dp, bottom = 2.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            val toggleDescription = stringResource(R.string.todo_toggle_description, todo.text)
            Checkbox(
                checked = todo.done,
                onCheckedChange = onToggle,
                modifier = Modifier.semantics { contentDescription = toggleDescription },
            )
            Text(
                text = todo.text,
                style = MaterialTheme.typography.bodyMedium,
                color = if (todo.done) {
                    MaterialTheme.colorScheme.onSurfaceVariant
                } else {
                    MaterialTheme.colorScheme.onSurface
                },
                textDecoration = if (todo.done) TextDecoration.LineThrough else null,
                modifier = Modifier.weight(1f),
                maxLines = 4,
                overflow = TextOverflow.Ellipsis,
            )
            val deleteDescription = stringResource(R.string.todo_delete_description, todo.text)
            IconButton(
                onClick = onDelete,
                modifier = Modifier.semantics { contentDescription = deleteDescription },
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
    QuietCard(
        modifier = Modifier
            .testTag("worker_card_${worker.id}"),
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(14.dp),
            verticalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .testTag("worker_card_open_${worker.id}")
                    .clickable(onClick = onOpen),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    text = worker.name.ifBlank { worker.brief.lineSequence().firstOrNull().orEmpty().ifBlank { worker.id } },
                    style = MaterialTheme.typography.titleSmall,
                    fontWeight = FontWeight.SemiBold,
                    color = MaterialTheme.colorScheme.onSurface,
                    modifier = Modifier.weight(1f),
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                )
                Spacer(Modifier.width(8.dp))
                Text(
                    text = workerStatusLabel(worker.status),
                    style = MaterialTheme.typography.labelMedium,
                    color = MaterialTheme.colorScheme.primary,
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
                color = if (error != null) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurfaceVariant,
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
                        modifier = Modifier.testTag("worker_overflow"),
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
        LazyColumn(
            modifier = Modifier
                .fillMaxSize()
                .bottomBarAndImePadding(),
            contentPadding = PaddingValues(16.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            item(key = "header") {
                QuietCard {
                    Column(
                        modifier = Modifier.padding(16.dp),
                        verticalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        Text(
                            text = worker.name.ifBlank { worker.id },
                            style = MaterialTheme.typography.titleMedium,
                            fontWeight = FontWeight.SemiBold,
                            color = MaterialTheme.colorScheme.onSurface,
                        )
                        WorkerInfoLine(
                            stringResource(R.string.worker_status_label, workerStatusLabel(worker.status)),
                            maxLines = 4,
                            color = MaterialTheme.colorScheme.primary,
                        )
                        WorkerInfoLine(stringResource(R.string.worker_model_label, modelEffort))
                        WorkerInfoLine(stringResource(R.string.worker_project_label, projectName))
                        WorkerInfoLine(stringResource(R.string.worker_profile_label, profileName))
                        WorkerInfoLine(
                            stringResource(
                                R.string.worker_activity_label,
                                worker.currentActivity.ifBlank { stringResource(R.string.worker_none) },
                            ),
                            maxLines = 4,
                        )
                        WorkerInfoLine(stringResource(R.string.worker_turn_label, worker.turn))
                        if (worker.brief.isNotBlank()) {
                            WorkerInfoLine(stringResource(R.string.worker_brief_label, worker.brief), maxLines = 8)
                        }
                        worker.result?.takeIf { it.isNotBlank() }?.let { result ->
                            WorkerInfoLine(
                                stringResource(R.string.worker_result_label, result),
                                maxLines = 12,
                                color = MaterialTheme.colorScheme.onSurface,
                            )
                        }
                        worker.error?.takeIf { it.isNotBlank() }?.let { error ->
                            WorkerInfoLine(
                                stringResource(R.string.worker_error_label, error),
                                maxLines = 8,
                                color = MaterialTheme.colorScheme.error,
                            )
                        }
                        if (worker.changedPaths.isNotEmpty()) {
                            WorkerInfoLine(
                                stringResource(
                                    R.string.worker_changed_paths_label,
                                    worker.changedPaths.joinToString("\n"),
                                ),
                                maxLines = 12,
                            )
                        }
                        if (worker.testEvidence.isNotEmpty()) {
                            WorkerInfoLine(
                                stringResource(
                                    R.string.worker_test_evidence_label,
                                    worker.testEvidence.joinToString("\n"),
                                ),
                                maxLines = 12,
                            )
                        }
                        if (worker.createdAt > 0) {
                            WorkerInfoLine(
                                stringResource(R.string.worker_created_label, formatTime(worker.createdAt)),
                            )
                        }
                        if (worker.updatedAt > 0) {
                            WorkerInfoLine(
                                stringResource(R.string.worker_updated_label, formatTime(worker.updatedAt)),
                            )
                        }
                    }
                }
            }
            item(key = "steer") {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    if (state.pairedServer == null) {
                        Text(
                            text = stringResource(R.string.worker_unpaired_hint),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                    OutlinedTextField(
                        value = steerInput,
                        onValueChange = { value ->
                            steerInput = value
                            viewModel.onSteerDraftChanged(workerId, value)
                        },
                        modifier = Modifier
                            .fillMaxWidth()
                            .testTag("worker_detail_steer_input"),
                        label = { Text(stringResource(R.string.worker_steer_hint)) },
                        minLines = 2,
                        maxLines = 5,
                        shape = RoundedCornerShape(16.dp),
                    )
                    Button(
                        onClick = {
                            val message = steerInput.trim()
                            if (message.isNotEmpty()) {
                                viewModel.steerWorker(workerId, message) { success ->
                                    if (success) steerInput = ""
                                }
                            }
                        },
                        enabled = steerInput.isNotBlank(),
                        modifier = Modifier
                            .fillMaxWidth()
                            .testTag("worker_detail_steer_send"),
                    ) {
                        Text(stringResource(R.string.worker_steer_action))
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
