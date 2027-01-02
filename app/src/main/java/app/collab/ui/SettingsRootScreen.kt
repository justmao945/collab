package app.collab.ui

import androidx.compose.foundation.background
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
import app.collab.model.WallpaperIds
import app.collab.model.shortNodeId
import app.collab.provider.ProviderCatalog

@Composable
fun SettingsRootScreen(
    state: CollabUiState,
    viewModel: CollabViewModel,
) {
    val pairedNodes = state.pairedNodes
    val configuredProviders = ProviderCatalog.providers.count { state.providerKeyPresent[it.id] == true }
    val modelsSummary = stringResource(
        R.string.settings_models_summary,
        configuredProviders,
        ProviderCatalog.providers.size,
    )
    val nodeSummary = if (pairedNodes.isEmpty()) {
        stringResource(R.string.settings_node_unpaired_summary)
    } else {
        stringResource(
            R.string.settings_node_paired_summary,
            pairedNodes.joinToString(", ") { it.nodeName.ifBlank { shortNodeId(it.nodeId) } },
        )
    }
    val wallpaperDisplayId = if (state.wallpaper == WallpaperIds.CUSTOM && !state.customWallpaperAvailable) {
        WallpaperIds.DEFAULT
    } else {
        state.wallpaper
    }
    val wallpaperSummary = wallpaperLabel(wallpaperDisplayId)
    val memoryTotal = state.memory.global.size + state.memory.projects.values.sumOf { it.size }
    val memorySummary = if (memoryTotal == 0) {
        stringResource(R.string.memory_empty_subtitle)
    } else {
        stringResource(R.string.director_memory_count, memoryTotal)
    }
    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(MaterialTheme.colorScheme.background)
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
                            subtitle = stringResource(R.string.settings_agents_summary),
                            iconRes = R.drawable.ic_agent,
                            onClick = { viewModel.navigate(AppRoute.Agents) },
                            testTag = "settings_agent",
                        )
                        Hairline(Modifier.padding(start = 66.dp, end = 14.dp))
                        SettingsRow(
                            title = stringResource(R.string.director_memory_section),
                            subtitle = memorySummary,
                            iconRes = R.drawable.ic_memory,
                            onClick = { viewModel.navigate(AppRoute.Memory) },
                            testTag = "settings_memory",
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
                            title = stringResource(R.string.wallpaper_title),
                            subtitle = wallpaperSummary,
                            iconRes = R.drawable.ic_wallpaper,
                            onClick = { viewModel.navigate(AppRoute.Wallpaper) },
                            testTag = "settings_wallpaper",
                        )
                        Hairline(Modifier.padding(start = 66.dp, end = 14.dp))
                        SettingsRow(
                            title = stringResource(R.string.settings_node),
                            subtitle = nodeSummary,
                            iconRes = R.drawable.ic_node,
                            onClick = { viewModel.navigate(AppRoute.Node) },
                            testTag = "settings_node",
                        )
                        Hairline(Modifier.padding(start = 66.dp, end = 14.dp))
                        SettingsRow(
                            title = stringResource(R.string.settings_permissions),
                            subtitle = stringResource(R.string.settings_permissions_subtitle),
                            iconRes = R.drawable.ic_shield,
                            onClick = { viewModel.navigate(AppRoute.Permissions) },
                            testTag = "settings_permissions",
                        )
                        Hairline(Modifier.padding(start = 66.dp, end = 14.dp))
                        SettingsRow(
                            title = stringResource(R.string.resource_cache_settings_title),
                            subtitle = stringResource(R.string.resource_cache_subtitle),
                            iconRes = R.drawable.ic_resource_folder,
                            onClick = { viewModel.navigate(app.collab.ResourceCacheSettings) },
                            testTag = "settings_resource_cache",
                        )
                    }
                }
            }
        }
    }
}
