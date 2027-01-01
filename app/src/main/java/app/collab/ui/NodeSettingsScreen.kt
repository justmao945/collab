package app.collab.ui

import androidx.compose.foundation.background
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
import app.collab.AppRoute
import app.collab.CollabUiState
import app.collab.CollabViewModel
import app.collab.R
import app.collab.model.NodeEndpoint
import app.collab.model.NodeInfo
import app.collab.model.PairedNode
import app.collab.model.shortNodeId
import app.collab.net.SyncStatus
import java.text.DateFormat
import java.util.Date

/** Capabilities: paired Agent Node list with per-node status/path and pairing actions. */
@Composable
fun NodeSettingsScreen(
    state: CollabUiState,
    viewModel: CollabViewModel,
) {
    var unpairTarget by rememberSaveable { mutableStateOf<String?>(null) }
    val pairedNodes = state.pairedNodes
    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(MaterialTheme.colorScheme.background)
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
                if (state.pairingResetRequired) {
                    BannerMessage(
                        text = stringResource(R.string.node_pairing_reset_notice),
                        isError = true,
                        modifier = Modifier.testTag("node_pairing_reset_notice"),
                    )
                }
                if (pairedNodes.isEmpty()) {
                    QuietCard {
                        NodeUnpairedCard(state = state)
                    }
                } else {
                    CollabPrimaryButton(
                        text = stringResource(R.string.node_add_action),
                        onClick = { viewModel.navigate(AppRoute.PairScanner) },
                        modifier = Modifier
                            .fillMaxWidth()
                            .testTag("node_pair_button"),
                    )
                    pairedNodes.forEach { node ->
                        val nodeId = node.nodeId
                        NodeCard(
                            node = node,
                            info = state.nodeInfoByNode[nodeId],
                            sync = state.syncStatusByNode[nodeId] ?: SyncStatus(),
                            route = state.nodeRoutes[nodeId],
                            onRescan = { viewModel.navigate(AppRoute.PairScanner) },
                            onUnpair = { unpairTarget = nodeId },
                        )
                    }
                }
                if (pairedNodes.isEmpty()) {
                    CollabPrimaryButton(
                        text = stringResource(R.string.node_add_action),
                        onClick = { viewModel.navigate(AppRoute.PairScanner) },
                        modifier = Modifier
                            .fillMaxWidth()
                            .testTag("node_pair_button"),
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

    val target = unpairTarget
    if (target != null) {
        val node = pairedNodes.firstOrNull { it.nodeId == target }
        AlertDialog(
            onDismissRequest = { unpairTarget = null },
            title = { Text(stringResource(R.string.node_unpair_confirm_title)) },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    if (node != null) {
                        Text(
                            text = node.nodeName.ifBlank { shortNodeId(node.nodeId) },
                            style = MaterialTheme.typography.titleSmall,
                            fontWeight = FontWeight.SemiBold,
                            color = MaterialTheme.colorScheme.onSurface,
                        )
                    }
                    Text(stringResource(R.string.node_unpair_confirm_message))
                }
            },
            confirmButton = {
                TextButton(
                    onClick = {
                        unpairTarget = null
                        viewModel.unpairNode(target)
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
                TextButton(onClick = { unpairTarget = null }) {
                    Text(stringResource(R.string.action_cancel))
                }
            },
        )
    }
}

@Composable
private fun NodeUnpairedCard(state: CollabUiState) {
    Column(
        modifier = Modifier.padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            StatusDot(color = MaterialTheme.colorScheme.onSurfaceVariant, size = 8.dp)
            Spacer(Modifier.width(8.dp))
            Text(
                text = stringResource(R.string.node_status_label),
                style = MaterialTheme.typography.labelMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.weight(1f),
            )
            Text(
                text = stringResource(R.string.node_not_paired),
                style = MaterialTheme.typography.titleSmall,
                fontWeight = FontWeight.SemiBold,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.testTag("node_pair_state"),
            )
        }
        if (state.pairedNodes.isEmpty()) {
            Text(
                text = stringResource(R.string.node_unpaired_hint),
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.testTag("node_unpaired_hint"),
            )
        }
    }
}

@Composable
private fun NodeCard(
    node: PairedNode,
    info: NodeInfo?,
    sync: SyncStatus,
    route: NodeEndpoint?,
    onRescan: () -> Unit,
    onUnpair: () -> Unit,
) {
    val nodeId = node.nodeId
    val displayName = info?.nodeName?.takeIf { it.isNotBlank() } ?: node.nodeName
    val connected = sync.connected
    val syncing = sync.syncing
    val statusText = when {
        syncing -> stringResource(R.string.node_status_syncing)
        connected -> stringResource(R.string.node_status_connected)
        else -> stringResource(R.string.node_status_offline)
    }
    val statusColor = if (connected || syncing) {
        MaterialTheme.colorScheme.primary
    } else {
        MaterialTheme.colorScheme.onSurfaceVariant
    }
    val pathType = route?.let {
        stringResource(if (it.isLan) R.string.node_path_lan else R.string.node_path_relay)
    } ?: stringResource(R.string.node_path_none)
    val lastSynced = if (sync.lastSyncedAt > 0L) {
        DateFormat.getDateTimeInstance(DateFormat.MEDIUM, DateFormat.SHORT)
            .format(Date(sync.lastSyncedAt))
    } else {
        stringResource(R.string.node_last_synced_never)
    }
    QuietCard(modifier = Modifier.testTag("node_row_$nodeId")) {
        Column(
            modifier = Modifier.padding(14.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                StatusDot(color = statusColor, size = 8.dp)
                Spacer(Modifier.width(8.dp))
                Text(
                    text = displayName,
                    style = MaterialTheme.typography.titleSmall,
                    fontWeight = FontWeight.SemiBold,
                    color = MaterialTheme.colorScheme.onSurface,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier
                        .weight(1f)
                        .testTag("node_name_$nodeId"),
                )
            }
            NodeInfoLine(
                text = stringResource(R.string.node_short_id_label, shortNodeId(nodeId)),
                modifier = Modifier.testTag("node_short_id_$nodeId"),
            )
            Row(verticalAlignment = Alignment.CenterVertically) {
                StatusDot(color = statusColor, size = 6.dp)
                Spacer(Modifier.width(8.dp))
                Text(
                    text = statusText,
                    style = MaterialTheme.typography.labelMedium,
                    color = statusColor,
                    fontWeight = FontWeight.Medium,
                    modifier = Modifier.testTag("node_sync_state_$nodeId"),
                )
            }
            NodeInfoLine(
                text = stringResource(R.string.node_path_label, pathType),
                color = if (route != null) MaterialTheme.colorScheme.onSurface else MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.testTag("node_path_$nodeId"),
            )
            NodeInfoLine(
                text = stringResource(
                    R.string.node_origin_label,
                    node.endpoints.joinToString(" · ") { "${it.type}: ${it.url}" },
                ),
                maxLines = 3,
                modifier = Modifier.testTag("node_endpoints_$nodeId"),
            )
            info?.version?.takeIf { it.isNotBlank() }?.let { version ->
                NodeInfoLine(
                    text = stringResource(R.string.about_node_version, version),
                    modifier = Modifier.testTag("node_version_$nodeId"),
                )
            }
            NodeInfoLine(
                text = stringResource(R.string.node_last_synced_label, lastSynced),
                modifier = Modifier.testTag("node_last_synced_$nodeId"),
            )
            sync.lastError?.takeIf { it.isNotBlank() }?.let { error ->
                BannerMessage(
                    text = stringResource(R.string.node_sync_error, error.take(200)),
                    isError = true,
                    modifier = Modifier.testTag("node_sync_error_$nodeId"),
                )
            }
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(top = 4.dp),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                CollabSecondaryButton(
                    text = stringResource(R.string.node_rescan_action),
                    onClick = onRescan,
                    modifier = Modifier
                        .weight(1f)
                        .testTag("node_rescan_$nodeId"),
                )
                CollabSecondaryButton(
                    text = stringResource(R.string.node_unpair_action),
                    onClick = onUnpair,
                    destructive = true,
                    modifier = Modifier
                        .weight(1f)
                        .testTag("node_unpair_$nodeId"),
                )
            }
        }
    }
}

@Composable
private fun NodeInfoLine(
    text: String,
    color: Color = MaterialTheme.colorScheme.onSurfaceVariant,
    maxLines: Int = 2,
    modifier: Modifier = Modifier,
) {
    Text(
        text = text,
        style = CollabTypes.NodeMeta,
        color = color,
        maxLines = maxLines,
        overflow = TextOverflow.Ellipsis,
        modifier = modifier,
    )
}
