package app.collab.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import app.collab.CollabUiState
import app.collab.CollabViewModel
import app.collab.R
import app.collab.UiLogic
import app.collab.model.NodeAgent

/** Read-only list of built-in static child agents returned by the paired Agent Node. */
@Composable
fun ChildAgentsScreen(
    state: CollabUiState,
    viewModel: CollabViewModel,
) {
    val paired = state.pairedNode
    val agents = if (paired == null) emptyList() else UiLogic.visibleAgents(state.agents)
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
                .align(androidx.compose.ui.Alignment.CenterHorizontally)
                .fillMaxWidth(),
        ) {
            if (paired == null) {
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
                    QuietCard {
                        Column(modifier = Modifier.padding(6.dp)) {
                            agents.forEachIndexed { index, agent ->
                                if (index > 0) Hairline(Modifier.padding(start = 64.dp, end = 14.dp))
                                AgentReadOnlyRow(agent)
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun AgentReadOnlyRow(agent: NodeAgent) {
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
        onClick = null,
        testTag = "child_agent_row_${agent.id}",
    )
}
