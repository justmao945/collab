package app.collab.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.size
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import app.collab.AppRoute
import app.collab.CollabUiState
import app.collab.CollabViewModel
import app.collab.R
import app.collab.UiLogic
import app.collab.model.NodeAgentItem

/** Read-only flat list of built-in child agents aggregated across all paired Nodes. */
@Composable
fun ChildAgentsScreen(
    state: CollabUiState,
    viewModel: CollabViewModel,
) {
    val pairedNodes = state.pairedNodes
    val agents = if (pairedNodes.isEmpty()) emptyList() else UiLogic.visibleNodeAgents(state.agents)
    val syncUnavailable = childAgentsSyncUnavailable(state)
    Column(
        modifier = Modifier
            .fillMaxSize()
            .testTag("settings_child_agents_screen"),
    ) {
        CollabBackBar(
            title = stringResource(R.string.child_agents_title),
            onBack = { viewModel.back() },
            actions = {
                IconButton(
                    onClick = { viewModel.syncNow() },
                    modifier = Modifier
                        .size(48.dp)
                        .testTag("child_agents_refresh"),
                ) {
                    Icon(
                        imageVector = Icons.Default.Refresh,
                        contentDescription = stringResource(R.string.child_agents_refresh_description),
                        tint = MaterialTheme.colorScheme.onBackground,
                    )
                }
            },
        )
        SettingsScrollContent(
            modifier = Modifier
                .weight(1f)
                .align(Alignment.CenterHorizontally)
                .fillMaxWidth(),
        ) {
            if (pairedNodes.isEmpty()) {
                SettingsPageHint(stringResource(R.string.child_agents_unpaired))
                SettingsNotice(
                    title = stringResource(R.string.node_not_paired),
                    message = stringResource(R.string.node_unpaired_hint),
                )
            } else {
                SettingsPageHint(stringResource(R.string.child_agents_hint))
                if (syncUnavailable) {
                    BannerMessage(
                        text = stringResource(R.string.child_agents_sync_unavailable),
                        isError = true,
                        modifier = Modifier.testTag("child_agents_sync_unavailable"),
                    )
                }
                if (agents.isEmpty()) {
                    SettingsNotice(
                        title = stringResource(R.string.child_agents_empty),
                        message = stringResource(R.string.child_agents_empty_hint),
                        modifier = Modifier.testTag("child_agents_empty"),
                    )
                } else {
                    ChildAgentList(
                        agents = agents,
                        onOpen = { item ->
                            viewModel.navigate(AppRoute.ChildAgentDetail(item.agent.id, item.nodeId))
                        },
                    )
                }
            }
        }
    }
}

/** Shared frame-less read-only child agent cards with even spacing between rows. */
@Composable
internal fun ChildAgentList(
    agents: List<NodeAgentItem>,
    onOpen: (NodeAgentItem) -> Unit,
    modifier: Modifier = Modifier,
) {
    Column(
        modifier = modifier.fillMaxWidth(),
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        agents.forEach { item ->
            Box(modifier = Modifier.testTag("child_agent_row_${item.nodeId}_${item.agent.id}")) {
                ChildAgentCard(item = item, onClick = { onOpen(item) })
            }
        }
    }
}

@Composable
internal fun ChildAgentCard(
    item: NodeAgentItem,
    onClick: (() -> Unit)?,
    modifier: Modifier = Modifier,
) {
    val agent = item.agent
    val model = listOf(agent.modelName, agent.modelAlias)
        .firstOrNull { it.isNotBlank() }
        .orEmpty()
        .ifBlank { stringResource(R.string.worker_none) }
    val meta = buildList {
        agent.provider.takeIf { it.isNotBlank() }?.let(::add)
        agent.effort.takeIf { it.isNotBlank() }?.let {
            add("${stringResource(R.string.agent_effort_label)} ${effortLabel(it)}")
        }
        if (agent.revision > 0) add(stringResource(R.string.agent_revision, agent.revision))
    }.joinToString(" · ")
    AgentListCard(
        title = agent.name.ifBlank { agent.id },
        hint = agent.description,
        iconRes = R.drawable.ic_children,
        iconColor = workerStatusColor("idle"),
        modelLine = model,
        meta = meta,
        ready = true,
        statusText = agent.id,
        neutralStatus = true,
        onClick = onClick,
        testTag = "child_agent_row_${agent.id}",
        badge = item.nodeName.ifBlank { item.nodeId },
        modifier = modifier,
    )
}
