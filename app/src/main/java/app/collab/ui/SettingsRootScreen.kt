package app.collab.ui

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Row
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.core.content.pm.PackageInfoCompat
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
    val context = LocalContext.current
    val appVersion = remember {
        runCatching {
            val info = context.packageManager.getPackageInfo(context.packageName, 0)
            info.versionName.orEmpty().ifBlank { "?" } to PackageInfoCompat.getLongVersionCode(info)
        }.getOrNull()
    }
    val aboutSummary = if (appVersion != null) {
        stringResource(R.string.about_row_summary, appVersion.first, appVersion.second)
    } else {
        stringResource(R.string.about_row_summary_unknown)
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
                            subtitle = stringResource(R.string.settings_agents_summary),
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
                        AppLockRow(
                            enabled = state.appLockEnabled,
                            onCheckedChange = viewModel::setAppLockEnabled,
                        )
                    }
                }
                QuietCard {
                    Column(modifier = Modifier.padding(6.dp)) {
                        SettingsRow(
                            title = stringResource(R.string.about_title),
                            subtitle = aboutSummary,
                            iconRes = R.drawable.ic_info,
                            onClick = { viewModel.navigate(AppRoute.About) },
                            testTag = "settings_about",
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun AppLockRow(
    enabled: Boolean,
    onCheckedChange: (Boolean) -> Unit,
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .testTag("applock_row")
            .clickable(role = Role.Switch) { onCheckedChange(!enabled) }
            .padding(horizontal = 14.dp, vertical = 12.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Column(
            modifier = Modifier.weight(1f),
            verticalArrangement = Arrangement.spacedBy(2.dp),
        ) {
            Text(
                text = stringResource(R.string.applock_setting_title),
                style = MaterialTheme.typography.titleSmall,
                fontWeight = FontWeight.SemiBold,
                color = MaterialTheme.colorScheme.onSurface,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
            )
            Text(
                text = stringResource(R.string.applock_setting_subtitle),
                style = CollabTypes.FinePrint,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
            )
        }
        Switch(
            checked = enabled,
            onCheckedChange = onCheckedChange,
            modifier = Modifier.testTag("applock_switch"),
        )
    }
}
