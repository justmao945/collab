package app.collab.ui

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.consumeWindowInsets
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.ime
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.union
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import app.collab.AppRoute
import app.collab.CollabApplication
import app.collab.CollabUiState
import app.collab.CollabViewModel
import app.collab.FunctionItem
import app.collab.ProviderUsageState
import app.collab.R
import app.collab.TimelineChipState
import app.collab.UiLogic
import app.collab.provider.ProviderCatalog
import dev.chrisbanes.haze.HazeState
import dev.chrisbanes.haze.haze
import kotlinx.coroutines.launch

@Composable
fun ChatScreen(
    state: CollabUiState,
    viewModel: CollabViewModel,
    onComposerHeightChanged: (Int) -> Unit = {},
) {
    val container = (LocalContext.current.applicationContext as CollabApplication).container
    var showFunctions by rememberSaveable { mutableStateOf(false) }
    var showContextDetails by rememberSaveable { mutableStateOf(false) }
    var chipState by rememberSaveable(stateSaver = FollowStateSaver) {
        mutableStateOf(TimelineChipState.AtBottom)
    }
    val contextDismissDescription = stringResource(R.string.context_detail_dismiss)
    val listState = rememberLazyListState()
    val scope = rememberCoroutineScope()
    val hazeState = remember { HazeState() }
    val glassSolid = remember { mutableStateOf(false) }
    val userScrollActive = remember { mutableStateOf(false) }
    val timeline = state.timeline
    val latestTimeline = rememberUpdatedState(timeline)
    val currentProviderId = state.agentSettings.model.providerId
    val openWorker: (String, String?) -> Unit = remember(viewModel) {
        { workerId, nodeId -> viewModel.navigate(AppRoute.WorkerDetail(workerId, nodeId)) }
    }
    val retryPrompt: (String) -> Unit = remember(viewModel) {
        { promptId ->
            chipState = TimelineChipState.AtBottom
            viewModel.retryPrompt(promptId)
        }
    }
    var composerHeightPx by remember { mutableIntStateOf(0) }
    val density = LocalDensity.current
    val bottomInsets = WindowInsets.navigationBars.union(WindowInsets.ime)
    val composerHeightDp = with(density) { composerHeightPx.toDp() }
    val bottomContentPadding = composerHeightDp + 12.dp

    LaunchedEffect(showContextDetails, currentProviderId) {
        if (showContextDetails) viewModel.refreshProviderUsageIfStale(currentProviderId)
    }

    BackHandler(enabled = showFunctions || showContextDetails) {
        if (showContextDetails) {
            showContextDetails = false
        } else {
            showFunctions = false
        }
    }

    GlassScrollPhaseEffect(listState, glassSolid)
    TimelineFollowEffect(
        listState = listState,
        latestTimeline = latestTimeline,
        chipState = chipState,
        onChipStateChange = { chipState = it },
        userScrollActive = userScrollActive,
    )

    CompositionLocalProvider(LocalGlassSolid provides glassSolid) {
    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(MaterialTheme.colorScheme.background)
            .testTag("chat_screen"),
    ) {
        Box(modifier = Modifier.fillMaxSize().haze(hazeState)) {
            WallpaperBackdrop(
                wallpaperId = state.wallpaper,
                customAvailable = state.customWallpaperAvailable,
                modifier = Modifier.fillMaxSize(),
            )
        }
        Box(
            modifier = Modifier
                .fillMaxSize()
                .statusBarsPadding()
                .windowInsetsPadding(bottomInsets)
                .consumeWindowInsets(bottomInsets)
                .testTag("chat_inset_box"),
        ) {
            if (timeline.isEmpty() && !state.directorActive && state.streamingText.isEmpty()) {
                SelectionContainer(modifier = Modifier.fillMaxSize()) {
                    Box(
                        modifier = Modifier
                            .fillMaxSize()
                            .padding(bottom = bottomContentPadding),
                    ) {
                        EmptyChatState(
                            modifier = Modifier
                                .align(Alignment.Center)
                                .widthIn(max = 360.dp)
                                .fillMaxWidth(),
                        )
                    }
                }
            } else {
                SelectionContainer(modifier = Modifier.fillMaxSize()) {
                        Box(modifier = Modifier.fillMaxSize()) {
                            LazyColumn(
                                state = listState,
                                modifier = Modifier
                                    .align(Alignment.TopCenter)
                                    .widthIn(max = 720.dp)
                                    .fillMaxSize()
                                    .testTag("timeline_list"),
                                contentPadding = PaddingValues(
                                    start = 16.dp,
                                    end = 16.dp,
                                    top = 16.dp,
                                    bottom = bottomContentPadding,
                                ),
                                verticalArrangement = Arrangement.spacedBy(20.dp),
                            ) {
                                items(items = timeline, key = { it.id }) { item ->
                                    val workerNodeId = item.refId?.let { state.workerNodeId(it) }
                                    TimelineRow(
                                        item = item,
                                        worker = item.refId?.let { state.worker(it, workerNodeId) },
                                        workerNodeId = workerNodeId,
                                        workerNodeLabel = state.nodeLabel(workerNodeId),
                                        onOpenWorker = openWorker,
                                        onRetry = retryPrompt,
                                        hazeState = hazeState,
                                        glassReduced = state.directorActive,
                                    )
                                }
                            }
                        }
                    }
            }
            if (chipState == TimelineChipState.AtBottom) {
                Box(
                    modifier = Modifier
                        .align(Alignment.TopStart)
                        .size(1.dp)
                        .testTag("timeline_chip_at_bottom"),
                )
            }
            if (chipState == TimelineChipState.ScrolledUp && timeline.isNotEmpty()) {
                val jumpDescription = stringResource(R.string.timeline_jump_latest_description)
                Box(
                    modifier = Modifier
                        .align(Alignment.BottomCenter)
                        .padding(bottom = composerHeightDp + 10.dp)
                        .testTag("timeline_chip_scrolled_up"),
                    contentAlignment = Alignment.Center,
                ) {
                    Box(
                        modifier = Modifier
                            .defaultMinSize(minWidth = 48.dp, minHeight = 48.dp)
                            .testTag("timeline_jump_latest")
                            .semantics { contentDescription = jumpDescription }
                            .clickable(role = Role.Button) {
                                chipState = TimelineChipState.AtBottom
                                scope.launch { listState.animateScrollToItem(timeline.lastIndex) }
                            },
                        contentAlignment = Alignment.Center,
                    ) {
                        Surface(
                            shape = CircleShape,
                            color = MaterialTheme.colorScheme.surface,
                            contentColor = MaterialTheme.colorScheme.onSurface,
                            border = BorderStroke(1.dp, LocalCollabColors.current.cardBorder),
                            tonalElevation = 0.dp,
                            shadowElevation = 4.dp,
                        ) {
                            Text(
                                text = stringResource(R.string.timeline_jump_latest),
                                style = MaterialTheme.typography.labelMedium,
                                fontWeight = FontWeight.SemiBold,
                                modifier = Modifier.padding(horizontal = 16.dp, vertical = 12.dp),
                            )
                        }
                    }
                }
            }
            if (showFunctions || showContextDetails) {
                Box(
                    modifier = Modifier
                        .matchParentSize()
                        .background(MaterialTheme.colorScheme.scrim.copy(alpha = 0.22f))
                        .clickable(
                            interactionSource = remember { MutableInteractionSource() },
                            indication = null,
                            onClick = {
                                showFunctions = false
                                showContextDetails = false
                            },
                        )
                        .then(
                            if (showContextDetails) {
                                Modifier.semantics {
                                    contentDescription = contextDismissDescription
                                }
                            } else {
                                Modifier
                            },
                        )
                        .testTag(
                            if (showContextDetails) "context_detail_scrim" else "function_sheet_scrim",
                        ),
                )
                Box(
                    modifier = Modifier
                        .align(Alignment.BottomCenter)
                        .fillMaxWidth()
                        .padding(
                            start = 12.dp,
                            end = 12.dp,
                            top = 8.dp,
                            bottom = composerHeightDp + 8.dp,
                        ),
                    contentAlignment = Alignment.Center,
                ) {
                    if (showContextDetails) {
                        ContextUsagePanel(
                            lastPromptTokens = state.lastPromptTokens,
                            triggerTokens = state.agentSettings.thresholdTokens,
                            providerName = ProviderCatalog.resolve(
                                state.agentSettings.providerId,
                            ).name,
                            modelName = state.agentSettings.model.name,
                            effort = state.agentSettings.effort,
                            providerUsage = (state.providerUsage[currentProviderId]
                                as? ProviderUsageState.Ready)?.usage,
                            providerQuota = state.providerQuotas[currentProviderId],
                            nowEpochSeconds = container.nowEpochSeconds(),
                            modifier = Modifier
                                .widthIn(max = 720.dp)
                                .fillMaxWidth(),
                        )
                    } else {
                        FunctionPanel(
                            runningTasks = UiLogic.runningBadgeCount(state.workers),
                            onSelect = { item ->
                                showFunctions = false
                                viewModel.navigate(
                                    when (item) {
                                        FunctionItem.TASKS -> AppRoute.Tasks
                                        FunctionItem.SETTINGS -> AppRoute.Settings
                                    },
                                )
                            },
                            modifier = Modifier
                                .widthIn(max = 720.dp)
                                .fillMaxWidth(),
                        )
                    }
                }
            }
            Box(
                modifier = Modifier
                    .align(Alignment.BottomCenter)
                    .fillMaxWidth(),
            ) {
                ComposerBar(
                    state = state,
                    functionsOpen = showFunctions,
                    contextDetailsOpen = showContextDetails,
                    onDraftChange = { value ->
                        if (value.isNotEmpty()) showFunctions = false
                        showContextDetails = false
                        viewModel.onDraftChange(value)
                    },
                    onOpenFunctions = {
                        showContextDetails = false
                        showFunctions = !showFunctions
                    },
                    onToggleContextDetails = {
                        showFunctions = false
                        showContextDetails = !showContextDetails
                    },
                    onSend = {
                        showFunctions = false
                        showContextDetails = false
                        chipState = TimelineChipState.AtBottom
                        viewModel.sendDraft()
                    },
                    onStop = { viewModel.stopDirector() },
                    onHeightChanged = { height ->
                        composerHeightPx = height
                        onComposerHeightChanged(height)
                    },
                )
            }
        }
    }
    }
}

