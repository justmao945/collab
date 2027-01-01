package app.collab.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import app.collab.AppRoute
import app.collab.CollabUiState
import app.collab.CollabViewModel
import app.collab.R
import app.collab.provider.ModelCatalog
import app.collab.provider.ProviderCatalog
import app.collab.provider.ProviderSpec

@Composable
fun LargeModelsScreen(
    state: CollabUiState,
    viewModel: CollabViewModel,
) {
    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(MaterialTheme.colorScheme.background)
            .testTag("large_models_screen"),
    ) {
        CollabBackBar(
            title = stringResource(R.string.settings_large_models_title),
            onBack = { viewModel.back() },
        )
        Column(
            modifier = Modifier
                .weight(1f)
                .align(Alignment.CenterHorizontally)
                .widthIn(max = 640.dp)
                .fillMaxWidth()
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 16.dp, vertical = 12.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Text(
                text = stringResource(R.string.settings_provider_keys_hint),
                style = MaterialTheme.typography.bodySmall,
                fontSize = 12.sp,
                lineHeight = 18.sp,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(horizontal = 4.dp),
            )
            QuietCard {
                Column(modifier = Modifier.padding(6.dp)) {
                    ProviderCatalog.providers.forEachIndexed { index, provider ->
                        if (index > 0) {
                            Hairline(Modifier.padding(start = 64.dp, end = 14.dp))
                        }
                        ProviderHomeRow(provider = provider, state = state, viewModel = viewModel)
                    }
                }
            }
            Text(
                text = stringResource(R.string.provider_footnote),
                style = MaterialTheme.typography.labelSmall,
                fontSize = 11.sp,
                lineHeight = 16.sp,
                color = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.72f),
                modifier = Modifier.padding(horizontal = 4.dp, vertical = 4.dp),
            )
        }
    }
}

@Composable
private fun ProviderHomeRow(
    provider: ProviderSpec,
    state: CollabUiState,
    viewModel: CollabViewModel,
) {
    val prefix = providerPrefix(provider.id)
    val ready = state.providerKeyPresent[provider.id] == true
    val modelNames = ModelCatalog.modelsFor(provider.id).joinToString(" · ") { it.name }
    val subtitle = stringResource(
        if (provider.id == ProviderCatalog.KIMI_CODE) {
            R.string.provider_subtitle_kimi
        } else {
            R.string.provider_subtitle_opencode
        },
        modelNames,
    )
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .heightIn(min = 64.dp)
            .testTag("provider_row_$prefix")
            .clickable(role = Role.Button) {
                viewModel.navigate(AppRoute.ProviderDetail(provider.id))
            }
            .padding(horizontal = 8.dp, vertical = 7.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        ProviderMark(provider = provider, size = 44.dp)
        Column(
            modifier = Modifier.weight(1f),
            verticalArrangement = Arrangement.spacedBy(2.dp),
        ) {
            Text(
                text = provider.name,
                style = MaterialTheme.typography.titleSmall,
                fontSize = 15.5.sp,
                fontWeight = FontWeight.SemiBold,
                color = MaterialTheme.colorScheme.onSurface,
            )
            Text(
                text = subtitle,
                style = MaterialTheme.typography.bodySmall,
                fontSize = 11.5.sp,
                lineHeight = 16.sp,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
            )
        }
        CollabStatusPill(
            text = stringResource(
                if (ready) R.string.provider_api_key_saved_state else R.string.provider_api_key_missing_state,
            ),
            containerColor = if (ready) {
                MaterialTheme.colorScheme.primary.copy(alpha = 0.12f)
            } else {
                MaterialTheme.colorScheme.surfaceVariant
            },
            contentColor = if (ready) {
                MaterialTheme.colorScheme.primary
            } else {
                MaterialTheme.colorScheme.onSurfaceVariant
            },
            modifier = Modifier.testTag("${prefix}_row_status"),
        )
        Icon(
            painter = painterResource(R.drawable.ic_chevron_right),
            contentDescription = null,
            tint = LocalCollabColors.current.chevron,
            modifier = Modifier.size(18.dp),
        )
    }
}
