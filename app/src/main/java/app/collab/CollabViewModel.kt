package app.collab

import android.app.Application
import android.net.Uri
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.viewModelScope
import app.collab.data.WorkerBriefStore
import app.collab.director.DirectorEngine
import app.collab.director.toActivityInfo
import app.collab.model.ChildAgentExecutorId
import app.collab.net.MultiNodeSyncController
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

class CollabViewModel(
    application: Application,
    internal val savedStateHandle: SavedStateHandle,
) : AndroidViewModel(application) {
    internal val container: AppContainer = (application as CollabApplication).container
    private val initialRoute: AppRoute = RouteCodec.decode(savedStateHandle[KEY_ROUTE])
    internal val _uiState = MutableStateFlow(
        CollabUiState(
            loading = true,
            route = initialRoute,
            draft = savedStateHandle.get<String>(KEY_DRAFT).orEmpty(),
        ),
    )
    val uiState: StateFlow<CollabUiState> = _uiState.asStateFlow()

    private val collectorJobs = mutableListOf<Job>()
    private val childAgents: ChildAgentsController by lazy {
        ChildAgentsController(
            scope = viewModelScope,
            fetchDetail = { agentId, nodeId -> container.fetchAgentDetail(agentId, nodeId) },
            saveExecutor = { executor ->
                container.stores?.settings?.setChildAgentExecutor(executor)
            },
            currentRoute = { _uiState.value.route },
            update = { transform -> _uiState.update(transform) },
            errorText = ::childAgentDetailErrorText,
            setMessage = ::setMessage,
        )
    }
    private val providerSettings: ProviderSettingsController by lazy {
        ProviderSettingsController(
            container = container,
            scope = viewModelScope,
            state = { _uiState.value },
            update = { transform -> _uiState.update(transform) },
            setMessage = ::setMessage,
            errorText = ::uiErrorText,
        )
    }

    private val wallpaper: WallpaperController by lazy {
        WallpaperController(
            container = container,
            scope = viewModelScope,
            update = { transform -> _uiState.update(transform) },
            setMessage = ::setMessage,
        )
    }

    private val nodeActions: NodeActionsController by lazy {
        NodeActionsController(
            container = container,
            scope = viewModelScope,
            savedStateHandle = savedStateHandle,
            state = { _uiState.value },
            update = { transform -> _uiState.update(transform) },
            setMessage = ::setMessage,
            errorText = ::uiErrorText,
            navigate = ::navigate,
            replace = ::replaceRoute,
        )
    }

    private val directorActions by lazy {
        DirectorActionsController(container, viewModelScope, { transform -> _uiState.update(transform) }, ::setMessage)
    }

    init {
        val storedStack = savedStateHandle.get<ArrayList<String>>(KEY_BACK_STACK)
        writeBackStack(RouteStack.decode(storedStack).orEmpty())
        viewModelScope.launch { openAndAttach() }
        viewModelScope.launch {
            container.taskCancelConfirmation.pending.collect { request ->
                _uiState.update { it.copy(pendingTaskCancel = request) }
            }
        }
        viewModelScope.launch {
            container.nodeSelectionConfirmation.pending.collect { request ->
                _uiState.update { it.copy(pendingNodeSelection = request) }
            }
        }
    }

    private suspend fun openAndAttach() {
        val opened = container.open()
        if (!opened) {
            _uiState.update {
                it.copy(
                    loading = false,
                    databaseFailure = container.lastOpenError ?: "Local database error",
                )
            }
            return
        }
        _uiState.update { it.copy(loading = false, databaseFailure = null) }
        val stores = container.stores
        val director = container.director
        val sync = container.sync
        if (stores != null && director != null && sync != null) {
            attachCollectors(director, sync)
        }
        stores?.let { directorActions.attach(it) }
        _uiState.update { it.copy(customWallpaperAvailable = container.hasCustomWallpaper()) }
        if (_uiState.value.route.isProviderRoute()) loadApiKeysForEditing()
        (_uiState.value.route as? AppRoute.ChildAgentDetail)?.let {
            loadChildAgentDetail(it.agentId, it.nodeId)
        }
        maybeRefreshRoute(_uiState.value.route)
    }

    private fun launchCollector(block: suspend () -> Unit) {
        collectorJobs += viewModelScope.launch {
            try {
                block()
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                // The encrypted database may close while this ViewModel is torn down on reset.
            }
        }
    }

    private val timelineMergeCache = TimelineMergeCache()

    private fun attachCollectors(director: DirectorEngine, sync: MultiNodeSyncController) {
        val stores = container.stores ?: return
        collectorJobs.forEach { it.cancel() }
        collectorJobs.clear()
        launchCollector {
            combine(stores.chat.observeTimeline(), director.state) { messages, directorState ->
                messages to directorState
            }.collect { (messages, directorState) ->
                _uiState.update {
                    it.copy(
                        timeline = timelineMergeCache.merge(
                            messages = messages,
                            streamingText = directorState.streamingText,
                            directorActive = directorState.active,
                            directorPhase = directorState.phase,
                            activeAssistantId = directorState.activeAssistantId,
                            activeCreatedAt = directorState.roundStartedAt.takeIf { it > 0 } ?: Long.MAX_VALUE,
                            activityInfo = directorState.toActivityInfo(),
                        ),
                        directorActive = directorState.active,
                        directorPhase = directorState.phase,
                        streamingText = directorState.streamingText,
                        lastPromptTokens = directorState.lastPromptTokens,
                        lastCachedPromptTokens = directorState.lastCachedPromptTokens,
                    )
                }
            }
        }
        launchCollector {
            stores.todos.observeAll().collect { list ->
                _uiState.update { it.copy(todo = list) }
            }
        }
        launchCollector {
            stores.memory.observe().collect { memory ->
                _uiState.update { it.copy(memory = memory) }
            }
        }
        launchCollector {
            stores.workers.workers.collect { workers ->
                _uiState.update {
                    it.copy(workers = workers, workerNodeIds = stores.workers.workerNodeIds())
                }
            }
        }
        launchCollector {
            stores.settings.observeSetting(WorkerBriefStore.KEY).collect { raw ->
                _uiState.update { it.copy(workerBriefs = WorkerBriefStore.decode(raw)) }
            }
        }
        launchCollector {
            combine(
                stores.cache.observePairedNodes(),
                stores.cache.catalog.agentsByNode,
                stores.cache.catalog.projectsByNode,
            ) { paired, agentsByNode, projectsByNode ->
                buildNodeItems(paired, agentsByNode, projectsByNode)
            }.collect { (agents, projects) ->
                _uiState.update { it.copy(agents = agents, projects = projects) }
            }
        }
        launchCollector {
            combine(
                stores.cache.observePairedNodes(),
                sync.statuses,
                sync.nodeInfos,
                stores.settings.observePairingResetNotice(),
            ) { pairedNodes, statuses, infos, reset ->
                NodeCollectorSnapshot(pairedNodes, statuses, infos, reset)
            }.collect { node ->
                _uiState.update { current ->
                    val ids = node.pairedNodes.map { it.nodeId }.toSet()
                    current.copy(
                        pairedNodes = node.pairedNodes,
                        syncStatusByNode = mergeNodeStatuses(current, node.pairedNodes, node.statuses),
                        nodeInfoByNode = node.infos.filterKeys { it in ids },
                        pairingResetRequired = node.resetRequired,
                    )
                }
            }
        }
        launchCollector {
            container.nodeRoutes.collect { routes ->
                _uiState.update { it.copy(nodeRoutes = routes) }
            }
        }
        launchCollector {
            combine(
                stores.settings.observeAgentSettings(),
                stores.settings.observeProviderKeyPresence(),
                stores.settings.observeChildAgentExecutor(),
            ) { settings, keyPresence, executor -> Triple(settings, keyPresence, executor) }
                .collect { (settings, keyPresence, executor) ->
                    _uiState.update {
                        it.copy(
                            agentSettings = settings,
                            providerKeyPresent = keyPresence,
                            childAgentExecutor = executor,
                        )
                    }
                }
        }
        launchCollector {
            container.providerQuotaStore.quotas.collect { quotas ->
                _uiState.update { it.copy(providerQuotas = quotas) }
            }
        }
        launchCollector {
            stores.settings.observeMaxParallelTasks().collect { maxParallel -> _uiState.update { it.copy(maxParallelTasks = maxParallel) } }
        }
        launchCollector {
            stores.settings.observeWallpaper().collect { wallpaper ->
                _uiState.update {
                    it.copy(
                        wallpaper = wallpaper,
                        customWallpaperAvailable = container.hasCustomWallpaper(),
                    )
                }
            }
        }
        launchCollector {
            stores.settings.observeScheduledAgentModel().collect { config ->
                _uiState.update { it.copy(scheduledAgentModel = config) }
            }
        }
        launchCollector {
            stores.settings.observeBuiltinTierModelOverrides().collect { overrides ->
                _uiState.update { it.copy(builtinTierModelOverrides = overrides) }
            }
        }
    }

    fun onDraftChange(value: String) = updateDraftValue(value)

    fun sendDraft() = submitDraft()

    fun back(): Boolean = navigateBackRoute()

    fun confirmTaskCancel(requestId: String) {
        container.taskCancelConfirmation.confirm(requestId)
    }

    fun declineTaskCancel(requestId: String) {
        container.taskCancelConfirmation.decline(requestId)
    }

    fun selectNodeForTask(requestId: String, nodeId: String) {
        container.nodeSelectionConfirmation.select(requestId, nodeId)
    }

    fun dismissNodeSelection(requestId: String) {
        container.nodeSelectionConfirmation.dismiss(requestId)
    }

    fun stopDirector() = directorActions.stop()

    fun retryPrompt(promptId: String) = directorActions.retry(promptId)

    fun deleteMemory(projectId: String?, key: String) = directorActions.deleteMemory(projectId, key)

    fun navigate(route: AppRoute) {
        val previousRoute = _uiState.value.route
        if (route == previousRoute) return
        writeBackStack(RouteStack.push(readBackStack(), previousRoute, route))
        applyRoute(route, previousRoute)
    }

    /** Finishes a transient screen (e.g. pairing) and replaces it with [route] without keeping it in history. */
    internal fun replaceRoute(route: AppRoute) {
        val previousRoute = _uiState.value.route
        if (route == previousRoute) return
        writeBackStack(RouteStack.replace(readBackStack(), previousRoute, route))
        applyRoute(route, previousRoute, NavDirection.Replace)
    }

    /** Deep-link entry always unwinds back to the Chat root. */
    fun openDeepLink(route: AppRoute) {
        val previousRoute = _uiState.value.route
        writeBackStack(listOf(AppRoute.Chat))
        applyRoute(route, previousRoute, NavDirection.Replace)
    }

    internal fun applyRoute(
        route: AppRoute,
        previousRoute: AppRoute,
        direction: NavDirection = NavDirection.Forward,
    ) {
        val wasProviderRoute = previousRoute.isProviderRoute()
        val isProviderRoute = route.isProviderRoute()
        val leavingProviders = wasProviderRoute && !isProviderRoute
        if (route !is AppRoute.ChildAgentDetail) {
            childAgents.cancelDetail()
        }
        _uiState.update {
            it.copy(
                route = route,
                navDirection = direction,
                childAgentDetailLoading = if (route is AppRoute.ChildAgentDetail) {
                    it.childAgentDetailLoading
                } else {
                    false
                },
                childAgentDetailError = if (route is AppRoute.ChildAgentDetail) {
                    it.childAgentDetailError
                } else {
                    null
                },
                keyTestStatus = if (leavingProviders) emptyMap() else it.keyTestStatus,
                keyTestRunning = if (leavingProviders) null else it.keyTestRunning,
                pairingOrigin = if (route == AppRoute.PairScanner) null else it.pairingOrigin,
                pairingError = if (route == AppRoute.PairScanner) null else it.pairingError,
            )
        }
        savedStateHandle[KEY_ROUTE] = RouteCodec.encode(route)
        if (isProviderRoute && !wasProviderRoute) loadApiKeysForEditing()
        if (route is AppRoute.ProviderDetail && _uiState.value.providerKeysLoadedReady) {
            loadProviderUsage(route.providerId)
        }
        if (route is AppRoute.ChildAgentDetail) loadChildAgentDetail(route.agentId, route.nodeId)
        maybeRefreshRoute(route)
    }

    fun loadChildAgentDetail(agentId: String, nodeId: String? = null) =
        childAgents.loadDetail(agentId, nodeId)

    fun setChildAgentExecutor(executor: ChildAgentExecutorId) =
        childAgents.selectExecutor(executor)

    fun setMaxParallelTasks(value: Int) = viewModelScope.launch { container.stores?.settings?.setMaxParallelTasks(value) }

    fun selectWallpaper(id: String) = wallpaper.select(id)

    fun importWallpaper(uri: Uri) = wallpaper.import(uri)

    fun notifyWallpaperPickerError() = wallpaper.notifyPickerError()

    fun consumeMessage() {
        _uiState.update { it.copy(message = null) }
    }

    fun loadApiKeysForEditing() = providerSettings.loadApiKeysForEditing()

    fun loadProviderUsage(providerId: String) = providerSettings.loadProviderUsage(providerId)

    fun refreshProviderUsageIfStale(providerId: String) =
        providerSettings.refreshProviderUsageIfStale(providerId)

    fun saveApiKey(providerId: String, input: String) = providerSettings.saveApiKey(providerId, input)

    fun clearApiKey(providerId: String) = providerSettings.clearApiKey(providerId)

    fun testApiKey(providerId: String, input: String) = providerSettings.testApiKey(providerId, input)

    fun saveAgentSettings(
        providerId: String,
        modelId: String,
        effort: String,
        thresholdPercent: Int,
        onResult: (Result<Unit>) -> Unit = {},
    ) = providerSettings.saveAgentSettings(providerId, modelId, effort, thresholdPercent, onResult)

    fun resetModelContext() = providerSettings.resetModelContext()

    fun pairWithQr(raw: String) = nodeActions.pairWithQr(raw)

    fun unpair() = nodeActions.unpair()

    fun unpairNode(nodeId: String) = nodeActions.unpair(nodeId)

    fun syncNow() = nodeActions.syncNow()

    fun onSteerDraftChanged(workerId: String, draft: String) =
        nodeActions.onSteerDraftChanged(workerId, draft)

    fun steerWorker(
        workerId: String,
        message: String,
        nodeId: String? = null,
        onResult: (Boolean) -> Unit = {},
    ) = nodeActions.steerWorker(workerId, message, nodeId, onResult)

    fun abortWorker(
        workerId: String,
        nodeId: String? = null,
        onResult: (Boolean) -> Unit = {},
    ) = nodeActions.abortWorker(workerId, nodeId, onResult)

    fun resetLocalData() {
        viewModelScope.launch {
            collectorJobs.forEach { it.cancel() }
            collectorJobs.clear()
            directorActions.detach()
            providerSettings.clearProviderUsageState()
            _uiState.update {
                it.copy(
                    loading = true,
                    databaseFailure = null,
                    providerKeyLoaded = emptyMap(),
                    providerKeysLoadedReady = false,
                    providerUsage = emptyMap(),
                    providerQuotas = emptyMap(),
                    keyTestRunning = null,
                    keyTestStatus = emptyMap(),
                )
            }
            val opened = container.resetLocalData()
            if (opened) {
                _uiState.update { it.clearedAfterReset(container.hasCustomWallpaper()) }
                savedStateHandle[KEY_DRAFT] = ""
                writeBackStack(emptyList())
                savedStateHandle.keys()
                    .filter { it.startsWith("pending_steer:") || it.startsWith("pending_abort:") }
                    .forEach { savedStateHandle.remove<String>(it) }
                val director = container.director
                val sync = container.sync
                if (director != null && sync != null) attachCollectors(director, sync)
                container.stores?.let { directorActions.attach(it) }
            } else {
                _uiState.update {
                    it.copy(
                        loading = false,
                        databaseFailure = container.lastOpenError ?: "Reset failed",
                    )
                }
            }
        }
    }

    private fun setMessage(message: UiText) {
        _uiState.update { it.copy(message = message) }
    }

    override fun onCleared() {
        collectorJobs.forEach { it.cancel() }
        collectorJobs.clear()
        directorActions.detach()
        childAgents.cancelDetail()
        container.sync?.watchWorker(null)
        super.onCleared()
    }

    internal fun readBackStack(): List<AppRoute> =
        RouteStack.decode(savedStateHandle.get<ArrayList<String>>(KEY_BACK_STACK)).orEmpty()

    internal fun writeBackStack(stack: List<AppRoute>) {
        savedStateHandle[KEY_BACK_STACK] = RouteStack.encode(stack)
    }

    companion object {
        const val KEY_ROUTE = "route"
        const val KEY_DRAFT = "draft"
        const val KEY_BACK_STACK = "back_stack"
    }
}
