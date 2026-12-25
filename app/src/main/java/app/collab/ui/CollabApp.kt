package app.collab.ui

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.material3.SnackbarDuration
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalConfiguration
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import app.collab.AppScreen
import app.collab.CollabViewModel
import app.collab.web.CollabWebController

@Composable
fun CollabApp(
    viewModel: CollabViewModel,
    webController: CollabWebController,
) {
    val state by viewModel.uiState.collectAsStateWithLifecycle()
    val snackbarHostState = remember { SnackbarHostState() }
    val messageText = state.message?.asString()
    val configuration = LocalConfiguration.current

    // Keep the retained WebView's theme and darkening settings in sync with the current UI mode.
    LaunchedEffect(configuration.uiMode) {
        webController.onConfigurationChanged(configuration)
    }

    LaunchedEffect(messageText) {
        if (messageText != null) {
            if (messageText.isNotBlank()) {
                snackbarHostState.showSnackbar(
                    message = messageText,
                    withDismissAction = true,
                    duration = SnackbarDuration.Long,
                )
            }
            viewModel.consumeMessage()
        }
    }

    Box(
        modifier = Modifier
            .fillMaxSize()
            .imePadding(),
    ) {
        when (state.screen) {
            AppScreen.LIST -> CollabListScreen(
                state = state,
                onOpenEntry = viewModel::openEntry,
                onScan = viewModel::showScanner,
                onRename = viewModel::renameEntry,
                onDelete = viewModel::deleteEntry,
            )

            AppScreen.SCANNER -> ScannerScreen(
                storageError = state.storageError,
                onScanned = viewModel::onScanned,
                onBack = viewModel::showList,
            )

            AppScreen.WEB -> WebScreen(
                state = state,
                controller = webController,
                onBack = viewModel::showList,
                onScan = viewModel::showScanner,
            )
        }

        SnackbarHost(
            hostState = snackbarHostState,
            modifier = Modifier
                .align(Alignment.BottomCenter)
                .navigationBarsPadding(),
        )
    }
}
