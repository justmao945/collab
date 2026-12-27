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
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.MoreVert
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
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import app.collab.CollabUiState
import app.collab.CollabViewModel
import app.collab.R
import app.collab.model.ACTIVE_WORKER_STATUSES
import app.collab.model.WorkerDisplay
import app.collab.model.WorkerSnapshot
import java.text.DateFormat
import java.util.Date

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
    val active = worker?.status in ACTIVE_WORKER_STATUSES
    val running = worker?.status == "running"

    LaunchedEffect(worker?.status) {
        if (worker != null && !running) onBottomBarHeightChanged(0)
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .testTag("worker_detail_screen"),
    ) {
        val title = worker?.name?.ifBlank {
            worker.brief.lineSequence().firstOrNull().orEmpty()
        }?.ifBlank { stringResource(R.string.worker_detail_title) }
            ?: stringResource(R.string.worker_detail_title)
        CollabBackBar(
            title = title,
            onBack = { viewModel.back() },
            actions = {
                if (active) {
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
        val projectName = WorkerDisplay.projectName(worker, state.projects)
            ?: worker.projectId.ifBlank { stringResource(R.string.worker_none) }
        val profileName = WorkerDisplay.profileName(worker, state.profiles)
            ?: worker.profileId.ifBlank { stringResource(R.string.worker_none) }
        val modelEffort = WorkerDisplay.modelEffortText(
            worker = worker,
            models = state.models,
            defaultEffortLabel = stringResource(R.string.effort_default),
        )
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
                    verticalArrangement = Arrangement.spacedBy(12.dp),
                ) {
                    item(key = "hero") {
                        WorkerHeroCard(
                            worker = worker,
                            projectName = projectName,
                            profileName = profileName,
                        )
                    }
                    item(key = "agent") {
                        WorkerAgentCard(
                            worker = worker,
                            modelEffort = modelEffort,
                            projectName = projectName,
                            profileName = profileName,
                        )
                    }
                    worker.result?.takeIf { it.isNotBlank() }?.let { result ->
                        item(key = "result") {
                            WorkerResultPanel(result = result)
                        }
                    }
                    if (worker.changedPaths.isNotEmpty()) {
                        item(key = "changed_paths") {
                            WorkerDataListPanel(
                                title = stringResource(R.string.worker_field_changed_paths),
                                items = worker.changedPaths,
                                cardTag = "worker_detail_changed_paths",
                                monospace = true,
                            )
                        }
                    }
                    if (worker.testEvidence.isNotEmpty()) {
                        item(key = "test_evidence") {
                            WorkerDataListPanel(
                                title = stringResource(R.string.worker_field_test_evidence),
                                items = worker.testEvidence,
                                cardTag = "worker_detail_test_evidence",
                                monospace = false,
                            )
                        }
                    }
                    if (!running) {
                        item(key = "steer_unavailable") {
                            Text(
                                text = stringResource(
                                    if (worker.status == "queued") {
                                        R.string.worker_queued_hint
                                    } else {
                                        R.string.worker_non_running_hint
                                    },
                                ),
                                style = MaterialTheme.typography.bodySmall,
                                fontSize = 12.sp,
                                lineHeight = 18.sp,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                modifier = Modifier
                                    .padding(horizontal = 4.dp)
                                    .testTag("worker_steer_unavailable"),
                            )
                        }
                    }
                    item(key = "bottom_space") { Spacer(Modifier.height(4.dp)) }
                }
            }
            if (running) {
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
                                                    color = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.74f),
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

