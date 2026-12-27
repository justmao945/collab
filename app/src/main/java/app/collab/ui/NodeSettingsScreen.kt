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

@Composable
fun NodeSettingsScreen(
    state: CollabUiState,
    viewModel: CollabViewModel,
) {
    var showRevokeConfirm by rememberSaveable { mutableStateOf(false) }
    val paired = state.pairedNode
    val syncStatus = state.syncStatus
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
                        verticalArrangement = Arrangement.spacedBy(6.dp),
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
                                modifier = Modifier.padding(top = 2.dp),
                            )
                        } else {
                            Hairline(Modifier.padding(vertical = 4.dp))
                            NodeInfoLine(
                                text = stringResource(R.string.node_name_label, paired.nodeName),
                                color = MaterialTheme.colorScheme.onSurface,
                                maxLines = 3,
                            )
                            NodeInfoLine(
                                text = stringResource(R.string.node_origin_label, paired.origin),
                                maxLines = 3,
                            )
                            NodeInfoLine(
                                text = stringResource(R.string.node_device_label, paired.deviceId),
                                maxLines = 2,
                            )
                            NodeInfoLine(
                                text = stringResource(
                                    R.string.node_cursor_label,
                                    state.syncCursor.epoch ?: "—",
                                    state.syncCursor.lastSeq,
                                ),
                                maxLines = 2,
                            )
                            Hairline(Modifier.padding(vertical = 4.dp))
                            val syncStateText = when {
                                syncStatus.usingWebSocket -> stringResource(R.string.node_sync_state_websocket)
                                syncStatus.connected -> stringResource(R.string.node_sync_state_polling)
                                else -> stringResource(R.string.node_sync_state_offline)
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
                                )
                            }
                            syncStatus.lastError?.takeIf { it.isNotBlank() }?.let { error ->
                                BannerMessage(
                                    text = stringResource(R.string.node_sync_error, error.take(200)),
                                    isError = true,
                                )
                            }
                        }
                    }
                }

                if (paired != null) {
                    QuietCard {
                        Column {
                            SettingsRow(
                                title = stringResource(R.string.node_projects_title),
                                subtitle = stringResource(R.string.node_projects_summary),
                                iconRes = R.drawable.ic_document,
                                onClick = { viewModel.navigate(AppRoute.NodeProjects) },
                                testTag = "node_projects_row",
                            )
                            Hairline(Modifier.padding(start = 64.dp, end = 14.dp))
                            SettingsRow(
                                title = stringResource(R.string.node_models_title),
                                subtitle = stringResource(R.string.node_models_summary),
                                iconRes = R.drawable.ic_models,
                                onClick = { viewModel.navigate(AppRoute.NodeModels) },
                                testTag = "node_models_row",
                            )
                            Hairline(Modifier.padding(start = 64.dp, end = 14.dp))
                            SettingsRow(
                                title = stringResource(R.string.node_profiles_title),
                                subtitle = stringResource(R.string.node_profiles_summary),
                                iconRes = R.drawable.ic_children,
                                onClick = { viewModel.navigate(AppRoute.ChildAgents) },
                                testTag = "node_profiles_row",
                            )
                            Hairline(Modifier.padding(start = 64.dp, end = 14.dp))
                            SettingsRow(
                                title = stringResource(R.string.node_providers_title),
                                subtitle = stringResource(R.string.node_providers_summary),
                                iconRes = R.drawable.ic_agent,
                                onClick = { viewModel.navigate(AppRoute.NodeProviders) },
                                testTag = "node_providers_row",
                            )
                            Hairline(Modifier.padding(start = 64.dp, end = 14.dp))
                            SettingsRow(
                                title = stringResource(R.string.node_config_title),
                                subtitle = stringResource(R.string.node_config_summary),
                                iconRes = R.drawable.ic_node,
                                onClick = { viewModel.navigate(AppRoute.NodeConfig) },
                                testTag = "node_config_row",
                            )
                            Hairline(Modifier.padding(start = 64.dp, end = 14.dp))
                            SettingsRow(
                                title = stringResource(R.string.node_devices_title),
                                subtitle = stringResource(R.string.node_devices_summary),
                                iconRes = R.drawable.ic_visibility,
                                onClick = { viewModel.navigate(AppRoute.NodeDevices) },
                                testTag = "node_devices_row",
                            )
                            Hairline(Modifier.padding(start = 64.dp, end = 14.dp))
                            SettingsRow(
                                title = stringResource(R.string.node_logs_title),
                                subtitle = stringResource(R.string.node_logs_summary),
                                iconRes = R.drawable.ic_document,
                                onClick = { viewModel.navigate(AppRoute.NodeLogs) },
                                testTag = "node_logs_row",
                            )
                        }
                    }
                }

                if (paired == null) {
                    CollabPrimaryButton(
                        text = stringResource(R.string.node_pair_action),
                        onClick = { viewModel.navigate(AppRoute.PairScanner) },
                        modifier = Modifier
                            .fillMaxWidth()
                            .testTag("node_pair_button"),
                    )
                } else {
                    CollabPrimaryButton(
                        text = stringResource(R.string.node_sync_now_action),
                        onClick = { viewModel.syncNow() },
                        enabled = !syncStatus.syncing,
                        modifier = Modifier
                            .fillMaxWidth()
                            .testTag("node_sync_button"),
                    )
                    CollabSecondaryButton(
                        text = stringResource(R.string.node_pair_action),
                        onClick = { viewModel.navigate(AppRoute.PairScanner) },
                        modifier = Modifier
                            .fillMaxWidth()
                            .testTag("node_pair_button"),
                    )
                    Hairline(Modifier.padding(vertical = 4.dp))
                    CollabSecondaryButton(
                        text = stringResource(R.string.node_revoke_action),
                        onClick = { showRevokeConfirm = true },
                        destructive = true,
                        modifier = Modifier
                            .fillMaxWidth()
                            .testTag("node_revoke_button"),
                    )
                }
                Spacer(Modifier.height(8.dp))
            }
        }
    }

    if (showRevokeConfirm) {
        AlertDialog(
            onDismissRequest = { showRevokeConfirm = false },
            title = { Text(stringResource(R.string.node_revoke_confirm_title)) },
            text = { Text(stringResource(R.string.node_revoke_confirm_message)) },
            confirmButton = {
                TextButton(
                    onClick = {
                        showRevokeConfirm = false
                        viewModel.revokePairing()
                    },
                    modifier = Modifier.testTag("node_revoke_confirm"),
                ) {
                    Text(
                        text = stringResource(R.string.node_revoke_confirm_action),
                        color = MaterialTheme.colorScheme.error,
                    )
                }
            },
            dismissButton = {
                TextButton(onClick = { showRevokeConfirm = false }) {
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
