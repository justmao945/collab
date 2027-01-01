package app.collab.ui

import androidx.compose.foundation.background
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
import app.collab.model.ChildAgentExecutorIds
import app.collab.model.catalogExecutors

/**
 * Level 1 of child agents: one card per executor present in the paired-node catalogs. Tapping a
 * card opens that executor's Small/Good/Slow tiers on the selected node.
 */
@Composable
fun ChildAgentsScreen(
    state: CollabUiState,
    viewModel: CollabViewModel,
) {
    val pairedNodes = state.pairedNodes
    val agents = if (pairedNodes.isEmpty()) emptyList() else UiLogic.visibleNodeAgents(state.agents)
    val executors = agents.catalogExecutors()
    val syncUnavailable = childAgentsSyncUnavailable(state)
    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(MaterialTheme.colorScheme.background)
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
                    EqualHeightColumn(
                        modifier = Modifier.fillMaxWidth(),
                        spacing = 12.dp,
                    ) {
                        for (executor in executors) {
                            ChildAgentGroupCard(
                                executorId = executor,
                                items = agents.filter { item ->
                                    ChildAgentExecutorIds.resolve(item.agent.executor, item.id) == executor
                                },
                                inUse = state.childAgentExecutor == executor,
                                onOpenGroup = { executorId, nodeId ->
                                    viewModel.navigate(AppRoute.ChildAgentGroup(executorId, nodeId))
                                },
                            )
                        }
                    }
                }
            }
        }
    }
}
