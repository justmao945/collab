package app.collab.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import app.collab.CollabViewModel
import app.collab.R
import app.collab.model.RESOURCE_CACHE_OPTIONS_MB
import app.collab.model.formatResourceBytes
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

@Composable
fun ResourceCacheSettingsScreen(
    viewModel: CollabViewModel,
) {
    val scope = rememberCoroutineScope()
    val repo = viewModel.container.resourceRepository
    var limitMb by remember { mutableIntStateOf(512) }
    var usedBytes by remember { mutableLongStateOf(0L) }
    var clearedNotice by remember { mutableStateOf(false) }

    LaunchedEffect(Unit) {
        limitMb = viewModel.container.stores?.settings?.getResourceCacheLimitMb() ?: 512
        usedBytes = withContext(Dispatchers.IO) { repo?.cacheSizeBytes() ?: 0L }
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(MaterialTheme.colorScheme.background)
            .testTag("resource_cache_screen"),
    ) {
        CollabBackBar(
            title = stringResource(R.string.resource_cache_settings_title),
            onBack = { viewModel.back() },
        )
        Column(
            modifier = Modifier
                .widthIn(max = 640.dp)
                .fillMaxWidth()
                .navigationBarsPadding()
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 16.dp, vertical = 12.dp),
            verticalArrangement = Arrangement.spacedBy(14.dp),
        ) {
            QuietCard {
                Column(modifier = Modifier.padding(16.dp)) {
                    Text(
                        text = stringResource(R.string.resource_cache_limit),
                        fontSize = 14.sp,
                        fontWeight = FontWeight.SemiBold,
                        modifier = Modifier.padding(bottom = 10.dp),
                    )
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        RESOURCE_CACHE_OPTIONS_MB.forEach { mb ->
                            val active = limitMb == mb
                            ResourceFilterPill(
                                label = "${mb} MB",
                                selected = active,
                                onClick = {
                                    limitMb = mb
                                    scope.launch {
                                        viewModel.container.stores?.settings?.setResourceCacheLimitMb(mb)
                                        withContext(Dispatchers.IO) { repo?.trimCache(mb * 1024L * 1024L) }
                                        usedBytes = withContext(Dispatchers.IO) { repo?.cacheSizeBytes() ?: 0L }
                                    }
                                },
                                tag = "resource_cache_limit_$mb",
                                modifier = Modifier.weight(1f),
                            )
                        }
                    }
                    Text(
                        text = stringResource(R.string.resource_cache_used, formatResourceBytes(usedBytes)),
                        fontSize = 12.5.sp,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier
                            .padding(top = 14.dp)
                            .testTag("resource_cache_used_text"),
                    )
                    Button(
                        onClick = {
                            scope.launch {
                                withContext(Dispatchers.IO) { repo?.clearCache() }
                                usedBytes = 0L
                                clearedNotice = true
                            }
                        },
                        colors = ButtonDefaults.buttonColors(
                            containerColor = MaterialTheme.colorScheme.surfaceVariant,
                            contentColor = MaterialTheme.colorScheme.onSurface,
                        ),
                        modifier = Modifier
                            .padding(top = 10.dp)
                            .fillMaxWidth()
                            .testTag("resource_cache_clear"),
                    ) { Text(stringResource(R.string.resource_cache_clear)) }
                    if (clearedNotice) {
                        Text(
                            text = stringResource(R.string.resource_cache_cleared),
                            fontSize = 12.sp,
                            color = MaterialTheme.colorScheme.primary,
                            modifier = Modifier
                                .padding(top = 8.dp)
                                .testTag("resource_cache_cleared_notice"),
                        )
                    }
                }
            }
            BannerMessage(text = stringResource(R.string.resource_cache_hint), isError = false)
        }
    }
}

