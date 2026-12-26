package app.collab.ui

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.SnackbarDuration
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import app.collab.AppRoute
import app.collab.CollabViewModel
import app.collab.R

@Composable
fun CollabApp(viewModel: CollabViewModel) {
    val state by viewModel.uiState.collectAsStateWithLifecycle()
    val snackbarHostState = remember { SnackbarHostState() }
    val messageText = state.message?.asString()

    LaunchedEffect(messageText) {
        if (messageText != null) {
            if (messageText.isNotBlank()) {
                snackbarHostState.showSnackbar(
                    message = messageText,
                    withDismissAction = true,
                    duration = SnackbarDuration.Short,
                )
            }
            viewModel.consumeMessage()
        }
    }

    val databaseFailure = state.databaseFailure
    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(MaterialTheme.colorScheme.background),
    ) {
        when {
            state.loading && databaseFailure == null -> LoadingScreen()
            databaseFailure != null -> DatabaseResetScreen(
                detail = databaseFailure,
                onReset = viewModel::resetLocalData,
            )

            else -> {
                BackHandler(enabled = state.route != AppRoute.Chat) {
                    viewModel.back()
                }
                when (val route = state.route) {
                    AppRoute.Chat -> ChatScreen(state = state, viewModel = viewModel)
                    AppRoute.Tasks -> TasksScreen(state = state, viewModel = viewModel)
                    is AppRoute.WorkerDetail -> WorkerDetailScreen(
                        workerId = route.workerId,
                        state = state,
                        viewModel = viewModel,
                    )
                    AppRoute.Documents -> DocumentsScreen(state = state, viewModel = viewModel)
                    is AppRoute.DocumentPreview -> DocumentPreviewScreen(
                        documentId = route.documentId,
                        state = state,
                        viewModel = viewModel,
                    )
                    is AppRoute.DocumentEditor -> DocumentEditorScreen(
                        documentId = route.documentId,
                        state = state,
                        viewModel = viewModel,
                    )
                    AppRoute.Settings -> SettingsRootScreen(viewModel = viewModel)
                    AppRoute.LargeModels -> LargeModelsScreen(state = state, viewModel = viewModel)
                    AppRoute.Agent -> AgentSettingsScreen(state = state, viewModel = viewModel)
                    AppRoute.ChildAgents -> ChildAgentsScreen(state = state, viewModel = viewModel)
                    is AppRoute.ChildProfileEdit -> ChildProfileEditScreen(
                        profileId = route.profileId,
                        state = state,
                        viewModel = viewModel,
                    )
                    AppRoute.Server -> ServerSettingsScreen(state = state, viewModel = viewModel)
                    AppRoute.PairScanner -> PairScannerScreen(state = state, viewModel = viewModel)
                }
            }
        }

        SnackbarHost(
            hostState = snackbarHostState,
            modifier = Modifier
                .align(Alignment.BottomCenter)
                .navigationBarsPadding()
                .padding(
                    start = 12.dp,
                    end = 12.dp,
                    bottom = if (state.route == AppRoute.Chat) 86.dp else 20.dp,
                ),
        )
        state.pendingTaskCancel?.let { request ->
            TaskCancelConfirmationDialog(
                request = request,
                onConfirm = { viewModel.confirmTaskCancel(request.id) },
                onDecline = { viewModel.declineTaskCancel(request.id) },
            )
        }
    }
}

@Composable
private fun LoadingScreen() {
    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(MaterialTheme.colorScheme.background)
            .testTag("loading_screen"),
        contentAlignment = Alignment.Center,
    ) {
        CircularProgressIndicator()
    }
}

@Composable
private fun DatabaseResetScreen(
    detail: String,
    onReset: () -> Unit,
) {
    var showConfirm by rememberSaveable { mutableStateOf(false) }
    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(MaterialTheme.colorScheme.background)
            .statusBarsPadding()
            .navigationBarsPadding()
            .padding(28.dp)
            .testTag("database_reset_screen"),
        verticalArrangement = Arrangement.Center,
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Text(
            text = stringResource(R.string.database_error_title),
            style = MaterialTheme.typography.titleLarge,
            fontWeight = FontWeight.SemiBold,
            color = MaterialTheme.colorScheme.onBackground,
            textAlign = TextAlign.Center,
        )
        Spacer(Modifier.height(12.dp))
        Text(
            text = stringResource(R.string.database_error_message),
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            textAlign = TextAlign.Center,
        )
        Spacer(Modifier.height(12.dp))
        Text(
            text = stringResource(R.string.database_error_detail, detail.take(300)),
            style = MaterialTheme.typography.bodySmall,
            fontFamily = FontFamily.Monospace,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            textAlign = TextAlign.Center,
        )
        Spacer(Modifier.height(24.dp))
        Button(
            onClick = { showConfirm = true },
            modifier = Modifier
                .fillMaxWidth()
                .testTag("database_reset_button"),
        ) {
            Text(stringResource(R.string.database_reset_action))
        }
    }

    if (showConfirm) {
        AlertDialog(
            onDismissRequest = { showConfirm = false },
            title = { Text(stringResource(R.string.database_reset_confirm_title)) },
            text = { Text(stringResource(R.string.database_reset_confirm_message)) },
            confirmButton = {
                TextButton(
                    onClick = {
                        showConfirm = false
                        onReset()
                    },
                    modifier = Modifier.testTag("database_reset_confirm"),
                ) {
                    Text(
                        text = stringResource(R.string.database_reset_confirm_action),
                        color = MaterialTheme.colorScheme.error,
                    )
                }
            },
            dismissButton = {
                TextButton(onClick = { showConfirm = false }) {
                    Text(stringResource(R.string.action_cancel))
                }
            },
        )
    }
}
