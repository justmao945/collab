package app.collab.ui

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Add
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
import app.collab.model.ChildProfile

@Composable
fun ChildAgentsScreen(
    state: CollabUiState,
    viewModel: CollabViewModel,
) {
    val paired = state.pairedNode
    val profiles = if (paired == null) emptyList() else UiLogic.visibleProfiles(state.profiles)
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
                val addEnabled = paired != null
                IconButton(
                    onClick = { viewModel.navigate(AppRoute.ChildProfileEdit(null)) },
                    enabled = addEnabled,
                    modifier = Modifier
                        .size(48.dp)
                        .testTag("child_agents_new"),
                ) {
                    Icon(
                        imageVector = Icons.Default.Add,
                        contentDescription = stringResource(R.string.child_agents_new),
                        tint = if (addEnabled) {
                            MaterialTheme.colorScheme.onBackground
                        } else {
                            MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.38f)
                        },
                    )
                }
            },
        )
        Box(
            modifier = Modifier
                .weight(1f)
                .fillMaxWidth(),
        ) {
            if (paired == null) {
                SettingsNotice(
                    title = stringResource(R.string.node_not_paired),
                    message = stringResource(R.string.child_agents_unpaired),
                    modifier = Modifier.align(Alignment.Center),
                )
            } else {
                SettingsScrollContent(
                    modifier = Modifier.align(Alignment.TopCenter),
                    spacing = 10.dp,
                ) {
                    SettingsPageHint(stringResource(R.string.child_agents_hint))
                    SettingsPageHint(
                        stringResource(
                            R.string.child_agents_synced_from,
                            paired.nodeName.ifBlank { paired.origin },
                        ),
                    )
                    if (syncUnavailable) {
                        BannerMessage(
                            text = stringResource(R.string.child_agents_sync_unavailable),
                            isError = false,
                        )
                    }
                    if (profiles.isEmpty()) {
                        SettingsNotice(
                            title = stringResource(R.string.child_agents_empty),
                            message = stringResource(R.string.child_agents_empty_hint),
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(top = 48.dp),
                        )
                    } else {
                        profiles.forEach { profile ->
                            ChildProfileRow(
                                profile = profile,
                                state = state,
                                onClick = {
                                    viewModel.navigate(AppRoute.ChildProfileEdit(profile.id))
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
private fun ChildProfileRow(
    profile: ChildProfile,
    state: CollabUiState,
    onClick: () -> Unit,
) {
    val model = state.models.firstOrNull { it.alias == profile.modelAlias }
    val modelEffort = UiLogic.modelEffortText(
        modelAlias = profile.modelAlias,
        modelName = model?.name,
        effort = profile.effort,
        models = state.models,
        defaultEffortLabel = stringResource(R.string.effort_default),
    )
    val meta = buildList {
        if (model != null) add(model.provider)
        if (profile.effort.isNotBlank()) {
            add("${stringResource(R.string.agent_effort_label)} ${effortLabel(profile.effort)}")
        }
    }.joinToString(" · ")
    AgentListCard(
        title = profile.name,
        hint = profile.intendedUse,
        iconRes = R.drawable.ic_children,
        iconColor = workerStatusColor("idle"),
        modelLine = modelEffort,
        meta = meta,
        ready = true,
        statusText = stringResource(R.string.child_profile_revision, profile.revision),
        neutralStatus = true,
        onClick = onClick,
        testTag = "profile_row_${profile.id}",
    )
}

