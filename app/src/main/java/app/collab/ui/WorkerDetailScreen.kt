package app.collab.ui

import androidx.compose.foundation.BorderStroke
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
import androidx.compose.foundation.layout.height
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
import androidx.compose.material3.CircularProgressIndicator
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
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import app.collab.CollabUiState
import app.collab.CollabViewModel
import app.collab.R
import app.collab.model.ACTIVE_WORKER_STATUSES
import app.collab.model.WorkerDisplay

@Composable
fun WorkerDetailScreen(
    workerId: String,
    state: CollabUiState,
    viewModel: CollabViewModel,
    nodeId: String? = null,
    onBottomBarHeightChanged: (Int) -> Unit = {},
) {
    val worker = state.worker(workerId, nodeId)
    val nodeLabel = state.nodeLabel(nodeId ?: state.workerNodeId(workerId))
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
            .background(MaterialTheme.colorScheme.background)
            .testTag("worker_detail_screen"),
    ) {
        val title = worker?.let { WorkerDisplay.title(it) }
            ?.ifBlank { stringResource(R.string.worker_detail_title) }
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
                modifier = Modifier
                    .fillMaxSize()
                    .testTag("worker_detail_loading"),
                contentAlignment = Alignment.Center,
            ) {
                CircularProgressIndicator(
                    modifier = Modifier.size(24.dp),
                    strokeWidth = 2.4.dp,
                    color = MaterialTheme.colorScheme.primary,
                )
            }
            return@Column
        }
        val projectName = WorkerDisplay.projectName(worker)
        val profileName = WorkerDisplay.profileName(worker)
        val modelEffort = WorkerDisplay.modelEffortText(
            worker = worker,
            defaultEffortLabel = stringResource(R.string.effort_default),
        )
        val sendSteer = {
            val message = steerInput.trim()
            if (message.isNotEmpty()) {
                viewModel.steerWorker(workerId, message, nodeId) { success ->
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
                    if (!nodeLabel.isNullOrBlank()) {
                        item(key = "node_badge") {
                            NodeBadge(
                                label = nodeLabel,
                                modifier = Modifier.testTag("worker_detail_node_badge"),
                            )
                        }
                    }
                    item(key = "hero") {
                        WorkerHeroCard(
                            worker = worker,
                            projectName = projectName,
                            profileName = profileName,
                        )
                    }
                    if (!state.workerBriefs[workerId].isNullOrBlank()) {
                        item(key = "brief") {
                            TaskBriefCard(
                                workerId = workerId,
                                brief = state.workerBriefs[workerId].orEmpty(),
                            )
                        }
                    }
                    item(key = "resources") {
                        WorkerResourcesSection(
                            workerId = workerId,
                            nodeId = nodeId ?: state.workerNodeId(workerId),
                            viewModel = viewModel,
                            resourceCountHint = worker.counts.resourceCount,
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
                        if (state.pairedNodes.isEmpty()) {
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
                        viewModel.abortWorker(workerId, nodeId)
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

