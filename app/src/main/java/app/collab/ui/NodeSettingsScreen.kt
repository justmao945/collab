package app.collab.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import app.collab.AppRoute
import app.collab.CollabUiState
import app.collab.CollabViewModel
import app.collab.R
import app.collab.UiLogic

/** Capabilities: read-only Node status/pair help plus built-in child agents. */
@Composable
fun NodeSettingsScreen(
    state: CollabUiState,
    viewModel: CollabViewModel,
) {
    var showUnpairConfirm by rememberSaveable { mutableStateOf(false) }
    val paired = state.pairedNode
    val info = state.nodeInfo
    val syncStatus = state.syncStatus
    val agents = if (paired == null) emptyList() else UiLogic.visibleAgents(state.agents)
    Column(
        modifier = Modifier
            .fillMaxSize()
            .testTag("settings_node_screen"),
    ) {
        CollabBackBar(
            title = stringResource(R.string.node_title),
            onBack = { viewModel.back() },
        )
        Box(
            modifier = Modifier
                .weight(1f)
                .fillMaxWidth(),
        ) {
            Column(
                modifier = Modifier
                    .align(Alignment.TopCenter)
                    .widthIn(max = 640.dp)
                    .fillMaxSize()
                    .navigationBarsPadding()
                    .verticalScroll(rememberScrollState())
                    .padding(horizontal = 16.dp, vertical = 8.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                QuietCard {
                    Column(
                        modifier = Modifier.padding(16.dp),
                        verticalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            StatusDot(
                                color = if (paired == null) {
                                    MaterialTheme.colorScheme.onSurfaceVariant
                                } else {
                                    MaterialTheme.colorScheme.primary
                                },
                                size = 8.dp,
                            )
                            Spacer(Modifier.width(8.dp))
                            Text(
                                text = stringResource(R.string.node_status_label),
                                style = MaterialTheme.typography.labelMedium,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                modifier = Modifier.weight(1f),
                            )
                            Text(
                                text = stringResource(
                                    if (paired == null) R.string.node_not_paired else R.string.node_paired,
                                ),
                                style = MaterialTheme.typography.titleSmall,
                                fontWeight = FontWeight.SemiBold,
                                color = if (paired == null) {
                                    MaterialTheme.colorScheme.onSurfaceVariant
                                } else {
                                    MaterialTheme.colorScheme.primary
                                },
                                modifier = Modifier.testTag("node_pair_state"),
                            )
                        }
                        if (paired == null && state.pairingResetRequired) {
                            BannerMessage(
                                text = stringResource(R.string.node_pairing_reset_notice),
                                isError = true,
                                modifier = Modifier.testTag("node_pairing_reset_notice"),
                            )
                        }
                        if (paired == null) {
                            Text(
                                text = stringResource(R.string.node_unpaired_hint),
                                style = MaterialTheme.typography.bodyMedium,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                modifier = Modifier.testTag("node_unpaired_hint"),
                            )
                        } else {
                            NodeInfoLine(
                                text = stringResource(
                                    R.string.node_name_label,
                                    info?.nodeName?.takeIf { it.isNotBlank() } ?: paired.nodeName,
                                ),
                                color = MaterialTheme.colorScheme.onSurface,
                                maxLines = 3,
                            )
                            NodeInfoLine(
                                text = stringResource(R.string.node_node_id_label, paired.nodeId),
                                maxLines = 2,
                            )
                            NodeInfoLine(
                                text = stringResource(R.string.node_origin_label, paired.origin),
                                maxLines = 3,
                            )
                            NodeInfoLine(
                                text = stringResource(R.string.node_device_label, paired.deviceId),
                                maxLines = 2,
                            )
                            info?.let { live ->
                                if (live.version.isNotBlank()) {
                                    NodeInfoLine(
                                        text = stringResource(R.string.node_version_label, live.version),
                                        maxLines = 2,
                                    )
                                }
                                if (live.startedAt.isNotBlank()) {
                                    NodeInfoLine(
                                        text = stringResource(R.string.node_started_label, live.startedAt),
                                        maxLines = 2,
                                    )
                                }
                            }
                            val syncStateText = if (syncStatus.connected) {
                                stringResource(R.string.node_sync_state_polling)
                            } else {
                                stringResource(R.string.node_sync_state_offline)
                            }
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                StatusDot(
                                    color = if (syncStatus.connected) {
                                        MaterialTheme.colorScheme.primary
                                    } else {
                                        MaterialTheme.colorScheme.onSurfaceVariant
                                    },
                                    size = 6.dp,
                                )
                                Spacer(Modifier.width(8.dp))
                                Text(
                                    text = syncStateText,
                                    style = MaterialTheme.typography.labelMedium,
                                    color = if (syncStatus.connected) {
                                        MaterialTheme.colorScheme.primary
                                    } else {
                                        MaterialTheme.colorScheme.onSurfaceVariant
                                    },
                                    fontWeight = FontWeight.Medium,
                                    modifier = Modifier.testTag("node_sync_state"),
                                )
                            }
                            syncStatus.lastError?.takeIf { it.isNotBlank() }?.let { error ->
                                BannerMessage(
                                    text = stringResource(R.string.node_sync_error, error.take(200)),
                                    isError = true,
                                    modifier = Modifier.testTag("node_sync_error"),
                                )
                            }
                            Text(
                                text = stringResource(
                                    R.string.node_readonly_summary,
                                    state.projects.size,
                                    state.agents.size,
                                ),
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                modifier = Modifier.testTag("node_readonly_summary"),
                            )
                        }
                    }
                }

                if (paired == null) {
                    CollabPrimaryButton(
                        text = stringResource(R.string.node_add_child_agent_action),
                        onClick = { viewModel.navigate(AppRoute.PairScanner) },
                        modifier = Modifier
                            .fillMaxWidth()
                            .testTag("node_pair_button"),
                    )
                } else {
                    if (agents.isEmpty()) {
                        SettingsNotice(
                            title = stringResource(R.string.child_agents_empty),
                            message = stringResource(R.string.child_agents_empty_hint),
                            modifier = Modifier.testTag("capabilities_agents_empty"),
                        )
                    } else {
                        ChildAgentList(
                            agents = agents,
                            onOpen = { agentId ->
                                viewModel.navigate(AppRoute.ChildAgentDetail(agentId))
                            },
                        )
                    }
                    CollabSecondaryButton(
                        text = stringResource(R.string.node_rescan_action),
                        onClick = { viewModel.navigate(AppRoute.PairScanner) },
                        modifier = Modifier
                            .fillMaxWidth()
                            .testTag("node_rescan_button"),
                    )
                    CollabSecondaryButton(
                        text = stringResource(R.string.node_unpair_action),
                        onClick = { showUnpairConfirm = true },
                        destructive = true,
                        modifier = Modifier
                            .fillMaxWidth()
                            .testTag("node_unpair_button"),
                    )
                }
                Text(
                    text = stringResource(R.string.node_desktop_config_hint),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                Spacer(Modifier.height(8.dp))
            }
        }
    }

    if (showUnpairConfirm) {
        AlertDialog(
            onDismissRequest = { showUnpairConfirm = false },
            title = { Text(stringResource(R.string.node_unpair_confirm_title)) },
            text = { Text(stringResource(R.string.node_unpair_confirm_message)) },
            confirmButton = {
                TextButton(
                    onClick = {
                        showUnpairConfirm = false
                        viewModel.unpair()
                    },
                    modifier = Modifier.testTag("node_unpair_confirm"),
                ) {
                    Text(
                        text = stringResource(R.string.node_unpair_confirm_action),
                        color = MaterialTheme.colorScheme.error,
                    )
                }
            },
            dismissButton = {
                TextButton(onClick = { showUnpairConfirm = false }) {
                    Text(stringResource(R.string.action_cancel))
                }
            },
        )
    }
}

@Composable
private fun NodeInfoLine(
    text: String,
    color: Color = MaterialTheme.colorScheme.onSurfaceVariant,
    maxLines: Int = 2,
) {
    Text(
        text = text,
        style = MaterialTheme.typography.bodySmall,
        fontSize = 12.5.sp,
        lineHeight = 19.sp,
        color = color,
        maxLines = maxLines,
        overflow = TextOverflow.Ellipsis,
    )
}
