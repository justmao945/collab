package app.collab.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import app.collab.AppRoute
import app.collab.CollabUiState
import app.collab.CollabViewModel
import app.collab.R
import app.collab.UiLogic
import app.collab.provider.ProviderCatalog

@Composable
fun SettingsRootScreen(
    state: CollabUiState,
    viewModel: CollabViewModel,
) {
    val paired = state.pairedNode
    val profiles = if (paired == null) emptyList() else UiLogic.visibleProfiles(state.profiles)
    val settings = state.agentSettings
    val model = settings.model
    val provider = ProviderCatalog.require(model.providerId)
    val directorReady = state.providerKeyPresent[provider.id] == true
    val configuredProviders = ProviderCatalog.providers.count { state.providerKeyPresent[it.id] == true }
    val agentsSummary = stringResource(
        if (directorReady) R.string.settings_agents_summary else R.string.settings_agents_summary_not_ready,
        profiles.size,
        model.name,
    )
    val modelsSummary = stringResource(
        R.string.settings_models_summary,
        configuredProviders,
        ProviderCatalog.providers.size,
    )
    val nodeSummary = if (paired == null) {
        stringResource(R.string.settings_node_unpaired_summary)
    } else {
        stringResource(R.string.settings_node_paired_summary, paired.nodeName)
    }
    Column(
        modifier = Modifier
            .fillMaxSize()
            .testTag("settings_screen"),
    ) {
        CollabBackBar(
            title = stringResource(R.string.settings_title),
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
                    .padding(horizontal = 16.dp, vertical = 12.dp),
            ) {
                QuietCard {
                    Column(modifier = Modifier.padding(6.dp)) {
                        SettingsRow(
                            title = stringResource(R.string.settings_agent),
                            subtitle = agentsSummary,
                            iconRes = R.drawable.ic_agent,
                            onClick = { viewModel.navigate(AppRoute.Agents) },
                            testTag = "settings_agent",
                        )
                        Hairline(Modifier.padding(start = 66.dp, end = 14.dp))
                        SettingsRow(
                            title = stringResource(R.string.settings_large_models),
                            subtitle = modelsSummary,
                            iconRes = R.drawable.ic_models,
                            onClick = { viewModel.navigate(AppRoute.LargeModels) },
                            testTag = "settings_large_models",
                        )
                        Hairline(Modifier.padding(start = 66.dp, end = 14.dp))
                        SettingsRow(
                            title = stringResource(R.string.settings_node),
                            subtitle = nodeSummary,
                            iconRes = R.drawable.ic_node,
                            onClick = { viewModel.navigate(AppRoute.Node) },
                            testTag = "settings_node",
                        )
                    }
                }
                Text(
                    text = stringResource(R.string.settings_footnote),
                    style = MaterialTheme.typography.labelSmall,
                    fontSize = 11.5.sp,
                    color = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.6f),
                    textAlign = TextAlign.Center,
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(top = 16.dp),
                )
            }
        }
    }
}

@Composable
fun AgentsSettingsScreen(
    state: CollabUiState,
    viewModel: CollabViewModel,
) {
    val paired = state.pairedNode
    val profiles = if (paired == null) emptyList() else UiLogic.visibleProfiles(state.profiles)
    val settings = state.agentSettings
    val model = settings.model
    val provider = ProviderCatalog.require(model.providerId)
    val directorReady = state.providerKeyPresent[provider.id] == true
    val childModels = profiles.mapNotNull { profile ->
        state.models.firstOrNull { it.alias == profile.modelAlias }?.let { remoteModel ->
            remoteModel.name.ifBlank { remoteModel.alias }
        }
    }.distinct().take(2).joinToString(" · ")
    val childLine = when {
        paired == null -> stringResource(R.string.agent_child_none)
        profiles.isEmpty() -> stringResource(R.string.child_agents_empty)
        else -> stringResource(R.string.agent_child_count, profiles.size) +
            if (childModels.isNotBlank()) " · $childModels" else ""
    }
    val childNodeName = paired?.let { it.nodeName.ifBlank { it.origin } }.orEmpty()
    val childMeta = if (paired == null) {
        stringResource(R.string.node_unpaired_hint)
    } else {
        buildList {
            add(stringResource(R.string.child_agents_synced_from, childNodeName))
            profiles.firstOrNull()?.intendedUse?.takeIf { it.isNotBlank() }?.let(::add)
        }.joinToString(" · ")
    }
    val childSyncUnavailable = childAgentsSyncUnavailable(state)
    Column(
        modifier = Modifier
            .fillMaxSize()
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
                .widthIn(max = 640.dp)
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 16.dp, vertical = 12.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            SettingsPageHint(stringResource(R.string.settings_agents_page_hint))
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
                warning = if (directorReady) null else stringResource(R.string.agent_not_signed_in),
                warningActionLabel = if (directorReady) null else stringResource(R.string.agent_sign_in),
                onWarningAction = { viewModel.navigate(AppRoute.ProviderDetail(provider.id)) },
                onClick = { viewModel.navigate(AppRoute.Agent) },
                testTag = "agent_row_director",
            )
            AgentListCard(
                title = stringResource(R.string.child_agents_title),
                hint = stringResource(R.string.agent_child_hint),
                iconRes = R.drawable.ic_children,
                iconColor = workerStatusColor("idle"),
                modelLine = childLine,
                meta = childMeta,
                ready = paired != null,
                readyLabel = stringResource(R.string.node_paired),
                notReadyLabel = stringResource(R.string.node_not_paired),
                warning = if (childSyncUnavailable) {
                    stringResource(R.string.child_agents_sync_unavailable)
                } else {
                    null
                },
                warningActionLabel = if (childSyncUnavailable) {
                    stringResource(R.string.node_sync_now_action)
                } else {
                    null
                },
                onWarningAction = if (childSyncUnavailable) {
                    { viewModel.syncNow() }
                } else {
                    null
                },
                warningActionTag = "agent_children_sync_now",
                onClick = { viewModel.navigate(AppRoute.ChildAgents) },
                testTag = "agent_row_children",
            )
        }
    }
}
