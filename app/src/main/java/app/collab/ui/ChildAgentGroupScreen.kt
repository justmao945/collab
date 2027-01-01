package app.collab.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import app.collab.R
import app.collab.AppRoute
import app.collab.CollabUiState
import app.collab.CollabViewModel
import app.collab.UiLogic
import app.collab.model.ChildAgentExecutorId
import app.collab.model.ChildAgentExecutorIds
import app.collab.model.ChildAgentExecutorLabels
import app.collab.model.ChildAgentTier
import app.collab.model.agentsFor

/**
 * Level 2 of child agents: one executor's Small/Good/Slow tiers on one node. An in-use pill or
 * Use button at the top selects this executor for all tiers; each tier card shows the node's
 * read-only configuration and opens the read-only agent detail when tapped.
 */
@Composable
fun ChildAgentGroupScreen(
    executorId: ChildAgentExecutorId,
    state: CollabUiState,
    viewModel: CollabViewModel,
    nodeId: String? = null,
) {
    val pairedNodes = state.pairedNodes
    val agents = if (pairedNodes.isEmpty()) emptyList() else UiLogic.visibleNodeAgents(state.agents)
    val executorItems = agents.filter { item ->
        ChildAgentExecutorIds.resolve(item.agent.executor, item.id) == executorId
    }
    val executorNodeIds = executorItems.map { it.nodeId }.distinct()
    val effectiveNodeId = nodeId?.takeIf { it.isNotBlank() }
        ?: executorNodeIds.firstOrNull()
        ?: pairedNodes.firstOrNull()?.nodeId
    val nodeItems = executorItems.filter { it.nodeId == effectiveNodeId }
    val showNodeBadge = !nodeId.isNullOrBlank() || pairedNodes.size == 1
    val nodeLabel = if (showNodeBadge) state.nodeLabel(effectiveNodeId) else null
    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(MaterialTheme.colorScheme.background)
            .testTag("settings_child_agent_group_screen"),
    ) {
        CollabBackBar(
            title = ChildAgentExecutorLabels.title(executorId),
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
                    modifier = Modifier.testTag("child_agent_group_node_badge"),
                )
            }
            SettingsPageHint(executorDescription(executorId))
            val configured = executorItems.any { it.configured }
            if (state.childAgentExecutor == executorId) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(14.dp))
                        .background(MaterialTheme.colorScheme.primary.copy(alpha = 0.13f))
                        .testTag("child_agent_group_in_use")
                        .padding(horizontal = 16.dp, vertical = 14.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.Center,
                ) {
                    Box(
                        modifier = Modifier
                            .size(8.dp)
                            .clip(CircleShape)
                            .background(MaterialTheme.colorScheme.primary),
                    )
                    Spacer(Modifier.width(8.dp))
                    Text(
                        text = stringResource(R.string.child_agent_group_in_use),
                        style = MaterialTheme.typography.labelLarge,
                        fontWeight = FontWeight.SemiBold,
                        color = MaterialTheme.colorScheme.primary,
                    )
                }
            } else {
                CollabPrimaryButton(
                    text = stringResource(
                        if (configured) R.string.child_agent_group_use
                        else R.string.child_agent_unconfigured,
                    ),
                    onClick = { viewModel.setChildAgentExecutor(executorId) },
                    enabled = configured,
                    modifier = Modifier
                        .fillMaxWidth()
                        .testTag("child_agent_group_use"),
                )
            }
            EqualHeightColumn(
                modifier = Modifier.fillMaxWidth(),
                spacing = 12.dp,
            ) {
                for (tier in ChildAgentTier.ordered) {
                    val item = nodeItems.agentsFor(tier, executorId).firstOrNull()
                    val override = if (executorId == ChildAgentExecutorIds.BUILTIN) {
                        state.builtinTierModelOverrides[tier.id]
                    } else {
                        null
                    }
                    ChildAgentGroupTierCard(
                        tier = tier,
                        executorId = executorId,
                        item = item,
                        onOpenDetail = { row ->
                            viewModel.navigate(
                                AppRoute.ChildAgentDetail(row.agent.id, row.nodeId),
                            )
                        },
                        override = override,
                    )
                }
            }
        }
    }
}
