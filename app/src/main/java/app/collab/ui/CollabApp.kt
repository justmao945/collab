package app.collab.ui

import androidx.activity.compose.BackHandler
import androidx.compose.animation.AnimatedContent
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.ime
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.union
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.SnackbarDuration
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.saveable.rememberSaveableStateHolder
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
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
import app.collab.RouteCodec

@Composable
fun CollabApp(viewModel: CollabViewModel) {
    val state by viewModel.uiState.collectAsStateWithLifecycle()
    val snackbarHostState = remember { SnackbarHostState() }
    val messageText = state.message?.asString()
    var bottomBarRoute by remember { mutableStateOf<AppRoute?>(null) }
    var bottomBarHeightPx by remember { mutableIntStateOf(0) }
    var lastChatComposerHeightPx by remember { mutableIntStateOf(0) }
    val density = LocalDensity.current
    val bottomBarHeight = with(density) { bottomBarHeightPx.toDp() }
    val saveableStateHolder = rememberSaveableStateHolder()
    val keyboardController = LocalSoftwareKeyboardController.current
    val reportBottomBar: (AppRoute, Int) -> Unit = { route, heightPx ->
        bottomBarRoute = route
        bottomBarHeightPx = heightPx
        if (route == AppRoute.Chat) lastChatComposerHeightPx = heightPx
    }

    LaunchedEffect(state.route) {
        keyboardController?.hide()
        snackbarHostState.currentSnackbarData?.dismiss()
    }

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
        WallpaperBackdrop(
            wallpaperId = state.wallpaper,
            customAvailable = state.customWallpaperAvailable,
            modifier = Modifier.fillMaxSize(),
        )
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
                val navDirection = rememberUpdatedState(state.navDirection)
                AnimatedContent(
                    targetState = state.route,
                    contentKey = { RouteCodec.encode(it) },
                    transitionSpec = { routeTransition(navDirection.value) },
                    modifier = Modifier.fillMaxSize(),
                ) { targetRoute ->
                    saveableStateHolder.SaveableStateProvider(RouteCodec.encode(targetRoute)) {
                        when (val route = targetRoute) {
                            AppRoute.Chat -> ChatScreen(
                                state = state,
                                viewModel = viewModel,
                                initialComposerHeightPx = lastChatComposerHeightPx,
                                onComposerHeightChanged = { reportBottomBar(AppRoute.Chat, it) },
                            )
                            AppRoute.Tasks -> TasksScreen(state = state, viewModel = viewModel)
                            is AppRoute.WorkerDetail -> WorkerDetailScreen(
                                workerId = route.workerId,
                                nodeId = route.nodeId,
                                state = state,
                                viewModel = viewModel,
                                onBottomBarHeightChanged = { reportBottomBar(route, it) },
                            )
                            AppRoute.Settings -> SettingsRootScreen(state = state, viewModel = viewModel)
                            AppRoute.Agents -> AgentsSettingsScreen(state = state, viewModel = viewModel)
                            AppRoute.ChildAgents -> ChildAgentsScreen(state = state, viewModel = viewModel)
                            is AppRoute.ChildAgentGroup -> ChildAgentGroupScreen(
                                executorId = route.executorId,
                                nodeId = route.nodeId,
                                state = state,
                                viewModel = viewModel,
                            )
                            is AppRoute.ChildAgentDetail -> ChildAgentDetailScreen(
                                agentId = route.agentId,
                                nodeId = route.nodeId,
                                state = state,
                                viewModel = viewModel,
                            )
                            is AppRoute.ChildAgentTierModel -> AgentModelPickerScreen(
                                state = state,
                                viewModel = viewModel,
                                target = ModelPickerTarget.ChildTier(route.tierId, route.nodeId),
                            )
                            AppRoute.LargeModels -> LargeModelsScreen(state = state, viewModel = viewModel)
                            is AppRoute.ProviderDetail -> ProviderDetailScreen(
                                providerId = route.providerId,
                                state = state,
                                viewModel = viewModel,
                            )
                            AppRoute.Agent -> AgentSettingsScreen(state = state, viewModel = viewModel)
                            AppRoute.AgentModel -> AgentModelPickerScreen(state = state, viewModel = viewModel)
                            AppRoute.ScheduledAgent -> ScheduledAgentSettingsScreen(
                                state = state,
                                viewModel = viewModel,
                            )
                            AppRoute.ScheduledAgentModel -> AgentModelPickerScreen(
                                state = state,
                                viewModel = viewModel,
                                target = ModelPickerTarget.ScheduledTask,
                            )
                            AppRoute.Wallpaper -> WallpaperScreen(state = state, viewModel = viewModel)
                            AppRoute.Memory -> MemoryScreen(state = state, viewModel = viewModel)
                            AppRoute.Permissions -> PermissionsScreen(viewModel = viewModel)
                            is app.collab.Resources -> ResourcesScreen(
                                state = state,
                                viewModel = viewModel,
                                workerId = route.workerId,
                                nodeId = route.nodeId,
                            )
                            app.collab.ResourceCacheSettings -> ResourceCacheSettingsScreen(viewModel = viewModel)
                            is app.collab.ResourceImageViewer -> ResourceImageViewerScreen(
                                initialItem = route.item,
                                viewModel = viewModel,
                            )
                            is app.collab.ResourceWebPreview -> ResourceWebPreviewScreen(
                                item = route.item,
                                viewModel = viewModel,
                            )
                            is app.collab.ResourceTextPreview -> ResourceTextPreviewScreen(
                                item = route.item,
                                viewModel = viewModel,
                            )
                            AppRoute.Node -> NodeSettingsScreen(state = state, viewModel = viewModel)
                            AppRoute.PairScanner -> PairScannerScreen(state = state, viewModel = viewModel)
                        }
                    }
                }
            }
        }

        SnackbarHost(
            hostState = snackbarHostState,
            modifier = Modifier
                .align(Alignment.BottomCenter)
                .windowInsetsPadding(WindowInsets.navigationBars.union(WindowInsets.ime))
                .padding(
                    start = 12.dp,
                    end = 12.dp,
                    bottom = if (bottomBarRoute == state.route) {
                        bottomBarHeight + 6.dp
                    } else {
                        16.dp
                    },
                ),
        )
        state.pendingTaskCancel?.let { request ->
            TaskCancelConfirmationDialog(
                request = request,
                onConfirm = { viewModel.confirmTaskCancel(request.id) },
                onDecline = { viewModel.declineTaskCancel(request.id) },
            )
        }
        state.pendingNodeSelection?.let { request ->
            NodePickerDialog(
                request = request,
                onSelect = { nodeId -> viewModel.selectNodeForTask(request.id, nodeId) },
                onDismiss = { viewModel.dismissNodeSelection(request.id) },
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
        CircularProgressIndicator(
            modifier = Modifier.size(24.dp),
            strokeWidth = 2.4.dp,
            color = MaterialTheme.colorScheme.primary,
        )
    }
}

@Composable
private fun DatabaseResetScreen(
    detail: String,
    onReset: () -> Unit,
) {
    var showConfirm by rememberSaveable { mutableStateOf(false) }
    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(MaterialTheme.colorScheme.background)
            .statusBarsPadding()
            .navigationBarsPadding()
            .testTag("database_reset_screen"),
    ) {
        Column(
            modifier = Modifier
                .align(Alignment.Center)
                .widthIn(max = 480.dp)
                .fillMaxWidth()
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 24.dp, vertical = 28.dp),
            verticalArrangement = Arrangement.Center,
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            Text(
                text = stringResource(R.string.database_error_title),
                style = CollabTypes.ScreenTitle,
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
            Spacer(Modifier.height(14.dp))
            Surface(
                shape = RoundedCornerShape(12.dp),
                color = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.7f),
                contentColor = MaterialTheme.colorScheme.onSurfaceVariant,
                tonalElevation = 0.dp,
                modifier = Modifier.fillMaxWidth(),
            ) {
                Text(
                    text = stringResource(R.string.database_error_detail, detail.take(300)),
                    style = MaterialTheme.typography.bodySmall,
                    fontFamily = FontFamily.Monospace,
                    modifier = Modifier.padding(horizontal = 12.dp, vertical = 10.dp),
                )
            }
            Spacer(Modifier.height(24.dp))
            CollabPrimaryButton(
                text = stringResource(R.string.database_reset_action),
                onClick = { showConfirm = true },
                destructive = true,
                modifier = Modifier
                    .fillMaxWidth()
                    .testTag("database_reset_button"),
            )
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
