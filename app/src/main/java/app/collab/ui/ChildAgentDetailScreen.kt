package app.collab.ui

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import app.collab.CollabUiState
import app.collab.CollabViewModel
import app.collab.R
import app.collab.model.DEFAULT_THRESHOLD_PERCENT
import app.collab.model.NodeAgentDetail
import app.collab.provider.ProviderCatalog
import java.text.NumberFormat

/** Read-only detail for one built-in child agent fetched from the paired Node on entry. */
@Composable
fun ChildAgentDetailScreen(
    agentId: String,
    state: CollabUiState,
    viewModel: CollabViewModel,
    nodeId: String? = null,
) {
    val detail = state.childAgentDetail
    val nodeLabel = state.nodeLabel(nodeId)
    Column(
        modifier = Modifier
            .fillMaxSize()
            .testTag("settings_child_agent_detail_screen"),
    ) {
        CollabBackBar(
            title = detail?.name?.takeIf { it.isNotBlank() } ?: agentId,
            onBack = { viewModel.back() },
        )
        SettingsScrollContent(
            modifier = Modifier
                .weight(1f)
                .align(Alignment.CenterHorizontally)
                .fillMaxWidth(),
        ) {
            if (!nodeLabel.isNullOrBlank()) {
                NodeBadge(
                    label = nodeLabel,
                    modifier = Modifier.testTag("child_agent_detail_node_badge"),
                )
            }
            when {
                state.childAgentDetailLoading -> Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .heightIn(min = 180.dp)
                        .testTag("child_agent_detail_loading"),
                    contentAlignment = Alignment.Center,
                ) {
                    CircularProgressIndicator(
                        modifier = Modifier.testTag("child_agent_detail_progress"),
                        strokeWidth = 2.5.dp,
                    )
                }
                state.childAgentDetailError != null -> {
                    SettingsNotice(
                        title = stringResource(R.string.child_agent_detail_unavailable_title),
                        message = state.childAgentDetailError.asString(),
                        modifier = Modifier.testTag("child_agent_detail_error"),
                    )
                    CollabPrimaryButton(
                        text = stringResource(R.string.agent_retry),
                        onClick = { viewModel.loadChildAgentDetail(agentId, nodeId) },
                        modifier = Modifier
                            .fillMaxWidth()
                            .testTag("child_agent_detail_retry"),
                    )
                }
                detail != null -> ChildAgentDetailContent(detail)
                else -> SettingsNotice(
                    title = stringResource(R.string.child_agent_detail_unavailable_title),
                    message = stringResource(R.string.child_agent_not_found),
                    modifier = Modifier.testTag("child_agent_detail_error"),
                )
            }
        }
    }
}

@Composable
private fun ChildAgentDetailContent(detail: NodeAgentDetail) {
    // Node currently reports a fixed runtime compaction threshold; the DTO default preserves the
    // verified 50% behavior against the deployed protocol that does not send the field yet.
    val thresholdPercent = detail.contextThresholdPercent
        .takeIf { it in 1..100 }
        ?: DEFAULT_THRESHOLD_PERCENT
    val triggerTokens = detail.contextWindow.coerceAtLeast(0).toLong() *
        thresholdPercent / 100
    val tokenFormatter = remember { NumberFormat.getIntegerInstance() }
    val provider = ProviderCatalog.resolve(detail.provider)
    val providerLabel = ProviderCatalog.find(detail.provider)?.name
        ?: detail.provider.ifBlank { stringResource(R.string.worker_none) }
    val modelName = listOf(detail.modelName, detail.modelAlias, detail.modelId)
        .firstOrNull { it.isNotBlank() }
        ?: stringResource(R.string.worker_none)
    val effortText = if (detail.effort.isBlank()) {
        stringResource(R.string.worker_none)
    } else {
        effortLabel(detail.effort)
    }

    SettingsPageHint(detail.description.ifBlank { stringResource(R.string.worker_none) })

    SectionTitle(stringResource(R.string.settings_agent_route_section))
    AgentModelSummaryCard(
        provider = provider,
        providerLabel = providerLabel,
        modelName = modelName,
        contextWindowTokens = detail.contextWindow.takeIf { it > 0 }?.toLong(),
        statusText = stringResource(R.string.agent_read_only_status),
        statusHighlighted = false,
        statusTag = "child_agent_status",
        contentTag = "child_agent_detail_summary",
        onClick = null,
    )

    AgentPreferencesCard(
        effortContent = {
            AgentPreferenceHeader(
                title = stringResource(R.string.agent_effort_label),
                hint = stringResource(R.string.agent_effort_hint),
            )
            ReadOnlyPreferenceValue(
                text = effortText,
                valueTag = "child_agent_effort_value",
            )
        },
        thresholdContent = {
            AgentPreferenceHeader(
                title = stringResource(R.string.agent_threshold_title),
                hint = stringResource(
                    R.string.agent_threshold_hint,
                    thresholdPercent,
                    tokenFormatter.format(triggerTokens),
                ),
                titleTag = "child_agent_threshold_label",
            )
            Text(
                text = stringResource(R.string.agent_threshold_hint_child, thresholdPercent),
                style = MaterialTheme.typography.bodySmall,
                fontSize = 11.5.sp,
                lineHeight = 16.sp,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            ReadOnlyPreferenceValue(
                text = "$thresholdPercent%",
                valueTag = "child_agent_threshold_value",
            )
        },
    )

    AgentContextCard(
        prompt = detail.prompt.ifBlank { stringResource(R.string.worker_none) },
        tools = detail.tools.map { tool -> AgentContextTool(tool.name, tool.description) },
        tagPrefix = "child_agent",
    )
}
