package app.collab.ui

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.key
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import app.collab.CollabUiState
import app.collab.R
import app.collab.web.CollabWebController
import app.collab.web.WebLoadState

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun WebScreen(
    state: CollabUiState,
    controller: CollabWebController,
    onBack: () -> Unit,
    onScan: () -> Unit,
) {
    val entry = state.currentEntry
    val loading = state.loading

    BackHandler(onBack = onBack)

    // Trigger loading only when the entry ID or restoration loading state changes; title/name updates do not reload.
    LaunchedEffect(entry?.id, loading) {
        if (loading) return@LaunchedEffect
        if (entry != null) {
            controller.showEntry(entry)
        } else {
            controller.onNoEntry()
        }
    }

    // When leaving WEB (back to list/scan/destroy), only detach and clear navigation history; keep the WebView and page.
    DisposableEffect(Unit) {
        onDispose {
            controller.onHidden()
        }
    }

    Scaffold(
        topBar = {
            TopAppBar(
                title = {
                    Text(
                        text = entry?.displayName ?: stringResource(R.string.default_entry_name),
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                },
                navigationIcon = {
                    IconButton(onClick = onBack) {
                        Icon(
                            imageVector = Icons.AutoMirrored.Filled.ArrowBack,
                            contentDescription = stringResource(R.string.web_back_content_description),
                        )
                    }
                },
                actions = {
                    TextButton(
                        onClick = { entry?.let { controller.reload(it) } },
                        enabled = entry != null,
                    ) {
                        Text(stringResource(R.string.action_refresh))
                    }
                },
            )
        },
    ) { padding ->
        Column(
            modifier = Modifier
                .padding(padding)
                .fillMaxSize(),
        ) {
            state.storageError?.let { error ->
                StorageErrorBanner(message = error)
            }

            if (entry == null && loading) {
                RestoringSessionContent(
                    modifier = Modifier
                        .fillMaxWidth()
                        .weight(1f),
                )
            } else if (entry == null) {
                MissingEntryContent(
                    onBack = onBack,
                    onScan = onScan,
                    modifier = Modifier
                        .fillMaxWidth()
                        .weight(1f),
                )
            } else {
                val loadState = controller.loadState
                val error = loadState as? WebLoadState.Error
                val stale = controller.loadedEntryId != entry.id
                val showLoading = error == null && (stale || loadState is WebLoadState.Loading)

                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .weight(1f),
                ) {
                    val instance = controller.webViewInstance
                    key(instance) {
                        AndroidView(
                            factory = {
                                controller.detachFromParent()
                                controller.webView
                            },
                            modifier = Modifier.fillMaxSize(),
                        )
                    }

                    if (showLoading) {
                        Surface(
                            modifier = Modifier.fillMaxSize(),
                            color = MaterialTheme.colorScheme.background,
                        ) {
                            Column(
                                modifier = Modifier.fillMaxSize(),
                                verticalArrangement = Arrangement.Center,
                                horizontalAlignment = Alignment.CenterHorizontally,
                            ) {
                                CircularProgressIndicator()
                                Spacer(Modifier.height(12.dp))
                                Text(
                                    text = stringResource(R.string.web_loading),
                                    style = MaterialTheme.typography.bodyMedium,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                            }
                        }
                        LinearProgressIndicator(
                            modifier = Modifier
                                .fillMaxWidth()
                                .align(Alignment.TopCenter),
                        )
                    }

                    if (error != null) {
                        WebErrorContent(
                            error = error,
                            onRetry = { controller.reload(entry) },
                            onBack = onBack,
                            onScan = onScan,
                            modifier = Modifier.fillMaxSize(),
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun RestoringSessionContent(
    modifier: Modifier = Modifier,
) {
    Box(
        modifier = modifier,
        contentAlignment = Alignment.Center,
    ) {
        Column(
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            CircularProgressIndicator()
            Spacer(Modifier.height(12.dp))
            Text(
                text = stringResource(R.string.restoring_session),
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        LinearProgressIndicator(
            modifier = Modifier
                .fillMaxWidth()
                .align(Alignment.TopCenter),
        )
    }
}

@Composable
private fun WebErrorContent(
    error: WebLoadState.Error,
    onRetry: () -> Unit,
    onBack: () -> Unit,
    onScan: () -> Unit,
    modifier: Modifier = Modifier,
) {
    Surface(
        modifier = modifier,
        color = MaterialTheme.colorScheme.background,
    ) {
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(24.dp),
            verticalArrangement = Arrangement.Center,
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            Text(
                text = stringResource(R.string.web_error_title),
                style = MaterialTheme.typography.titleLarge,
            )
            Spacer(Modifier.height(8.dp))
            Text(
                text = error.message.asString(),
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                textAlign = TextAlign.Center,
            )
            Spacer(Modifier.height(24.dp))
            Button(
                onClick = onRetry,
                modifier = Modifier.fillMaxWidth(),
            ) {
                Text(stringResource(R.string.action_retry))
            }
            Spacer(Modifier.height(8.dp))
            OutlinedButton(
                onClick = onBack,
                modifier = Modifier.fillMaxWidth(),
            ) {
                Text(stringResource(R.string.action_back_to_list))
            }
            Spacer(Modifier.height(8.dp))
            TextButton(
                onClick = onScan,
                modifier = Modifier.fillMaxWidth(),
            ) {
                Text(stringResource(R.string.action_scan_again))
            }
        }
    }
}

@Composable
private fun MissingEntryContent(
    onBack: () -> Unit,
    onScan: () -> Unit,
    modifier: Modifier = Modifier,
) {
    Column(
        modifier = modifier.padding(24.dp),
        verticalArrangement = Arrangement.Center,
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Text(
            text = stringResource(R.string.web_empty_title),
            style = MaterialTheme.typography.titleLarge,
        )
        Spacer(Modifier.height(8.dp))
        Text(
            text = stringResource(R.string.web_empty_message),
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            textAlign = TextAlign.Center,
        )
        Spacer(Modifier.height(24.dp))
        Button(
            onClick = onBack,
            modifier = Modifier.fillMaxWidth(),
        ) {
            Text(stringResource(R.string.action_back_to_list))
        }
        Spacer(Modifier.height(8.dp))
        OutlinedButton(
            onClick = onScan,
            modifier = Modifier.fillMaxWidth(),
        ) {
            Text(stringResource(R.string.action_scan_again))
        }
    }
}
