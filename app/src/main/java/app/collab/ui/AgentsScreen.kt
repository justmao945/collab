package app.collab.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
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
import app.collab.model.ChildAgentExecutorLabels
import app.collab.model.shortNodeId
import app.collab.provider.ModelCatalog
import app.collab.provider.ProviderCatalog

/** Agents hub: local Chat settings plus the read-only cross-node child agent catalog. */
@Composable
fun AgentsSettingsScreen(
    state: CollabUiState,
    viewModel: CollabViewModel,
) {
    val pairedNodes = state.pairedNodes
    val agents = if (pairedNodes.isEmpty()) emptyList() else UiLogic.visibleNodeAgents(state.agents)
    val settings = state.agentSettings
    val model = settings.model
    val provider = ProviderCatalog.require(model.providerId)
    val directorReady = state.providerKeyPresent[provider.id] == true
    val scheduled = state.scheduledAgentModel
    val scheduledModel = ModelCatalog.resolve(scheduled.providerId, scheduled.modelId)
    val scheduledProvider = ProviderCatalog.resolve(scheduledModel.providerId)
    val childLine = when {
        pairedNodes.isEmpty() -> stringResource(R.string.agent_child_none)
        agents.isEmpty() -> stringResource(R.string.child_agents_empty)
        else -> ChildAgentExecutorLabels.title(state.childAgentExecutor)
    }
    val childMeta = if (pairedNodes.isEmpty()) {
        stringResource(R.string.settings_node_unpaired_summary)
    } else {
        stringResource(
            R.string.child_agents_synced_from,
            pairedNodes.joinToString(", ") { it.nodeName.ifBlank { shortNodeId(it.nodeId) } },
        )
    }
    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(MaterialTheme.colorScheme.background)
            .testTag("settings_agents_screen"),
    ) {
        CollabBackBar(
            title = stringResource(R.string.settings_agents_title),
            onBack = { viewModel.back() },
        )
        Column(
            modifier = Modifier
                .weight(1f)
                .fillMaxWidth()
                .align(Alignment.CenterHorizontally)
                .bottomBarAndImePadding()
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 16.dp, vertical = 12.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            SettingsPageHint(stringResource(R.string.settings_agents_page_hint))
            EqualHeightColumn(
                modifier = Modifier.fillMaxWidth(),
                spacing = 10.dp,
            ) {
                AgentListCard(
                    title = stringResource(R.string.settings_agent_title),
                    hint = stringResource(R.string.agent_director_hint),
                    iconRes = R.drawable.ic_agent,
                    iconColor = MaterialTheme.colorScheme.primary,
                    modelLine = model.name,
                    meta = listOf(
                        provider.name,
                        stringResource(R.string.agent_context_window, contextWindowText(model.contextWindowTokens)),
                        "${stringResource(R.string.agent_effort_label)} ${effortLabel(settings.effort)}",
                    ).joinToString(" · "),
                    ready = directorReady,
                    onClick = { viewModel.navigate(AppRoute.Agent) },
                    testTag = "agent_row_director",
                )
                AgentListCard(
                    title = stringResource(R.string.scheduled_agent_title),
                    hint = stringResource(R.string.scheduled_agent_hint),
                    iconRes = R.drawable.ic_agent,
                    iconColor = MaterialTheme.colorScheme.tertiary,
                    modelLine = scheduledModel.name,
                    meta = listOf(
                        scheduledProvider.name,
                        "${stringResource(R.string.agent_effort_label)} ${effortLabel(scheduled.effort)}",
                    ).joinToString(" · "),
                    ready = state.providerKeyPresent[scheduledModel.providerId] == true,
                    readyLabel = stringResource(R.string.scheduled_agent_ready),
                    notReadyLabel = stringResource(R.string.scheduled_agent_no_key),
                    onClick = { viewModel.navigate(AppRoute.ScheduledAgent) },
                    testTag = "agent_row_scheduled",
                )
                AgentListCard(
                    title = stringResource(R.string.child_agents_title),
                    hint = stringResource(R.string.agent_child_hint),
                    iconRes = R.drawable.ic_children,
                    iconColor = workerStatusColor("idle"),
                    modelLine = childLine,
                    meta = childMeta,
                    ready = pairedNodes.isNotEmpty(),
                    readyLabel = stringResource(R.string.node_paired),
                    notReadyLabel = stringResource(R.string.node_not_paired),
                    onClick = { viewModel.navigate(AppRoute.ChildAgents) },
                    testTag = "agent_row_children",
                )
            }
        }
    }
}
