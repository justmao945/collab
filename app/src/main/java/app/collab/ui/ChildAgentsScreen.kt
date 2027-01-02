package app.collab.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import app.collab.AppRoute
import app.collab.CollabUiState
import app.collab.CollabViewModel
import app.collab.R
import app.collab.UiLogic
import app.collab.model.ChildAgentExecutorIds
import app.collab.model.MAX_MAX_PARALLEL_TASKS
import app.collab.model.MIN_MAX_PARALLEL_TASKS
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
            MaxParallelTasksCard(
                selected = state.maxParallelTasks,
                onSelect = viewModel::setMaxParallelTasks,
            )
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

@Composable
private fun MaxParallelTasksCard(
    selected: Int,
    onSelect: (Int) -> Unit,
) {
    QuietCard(modifier = Modifier.testTag("max_parallel_tasks_card")) {
        Column(
            modifier = Modifier.padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Text(
                text = stringResource(R.string.max_parallel_tasks_title),
                style = MaterialTheme.typography.titleSmall,
                fontWeight = FontWeight.SemiBold,
                color = MaterialTheme.colorScheme.onSurface,
            )
            Text(
                text = stringResource(R.string.max_parallel_tasks_hint),
                style = MaterialTheme.typography.bodySmall,
                fontSize = 12.5.sp,
                lineHeight = 19.sp,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                for (value in MIN_MAX_PARALLEL_TASKS..MAX_MAX_PARALLEL_TASKS) {
                    val active = selected == value
                    Surface(
                        modifier = Modifier
                            .weight(1f)
                            .heightIn(min = 48.dp)
                            .testTag("max_parallel_option_$value")
                            .selectable(
                                selected = active,
                                role = Role.RadioButton,
                                onClick = { onSelect(value) },
                            ),
                        shape = RoundedCornerShape(12.dp),
                        color = if (active) {
                            MaterialTheme.colorScheme.primary
                        } else {
                            MaterialTheme.colorScheme.surfaceVariant
                        },
                        contentColor = if (active) {
                            MaterialTheme.colorScheme.onPrimary
                        } else {
                            MaterialTheme.colorScheme.onSurface
                        },
                    ) {
                        Column(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalAlignment = Alignment.CenterHorizontally,
                            verticalArrangement = Arrangement.Center,
                        ) {
                            Text(
                                text = value.toString(),
                                fontSize = 15.sp,
                                fontWeight = FontWeight.SemiBold,
                            )
                        }
                    }
                }
            }
        }
    }
}
