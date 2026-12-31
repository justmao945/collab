package app.collab

import android.app.Application
import android.net.Uri
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.viewModelScope
import app.collab.director.DirectorEngine
import app.collab.model.ChildAgentExecutorId
import app.collab.model.ChildAgentTier
import app.collab.net.MultiNodeSyncController
import app.collab.net.QrPayloadParser
import java.util.UUID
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
    private val savedStateHandle: SavedStateHandle,
) : AndroidViewModel(application) {
    private val container: AppContainer = (application as CollabApplication).container
    private val _uiState = MutableStateFlow(
        CollabUiState(
            loading = true,
            route = RouteCodec.decode(savedStateHandle[KEY_ROUTE]),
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
        )
    }

    init {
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
                        timeline = UiLogic.mergeTimeline(
                            messages = messages,
                            streamingText = directorState.streamingText,
                            directorActive = directorState.active,
                            directorPhase = directorState.phase,
                            activeAssistantId = directorState.activeAssistantId,
                        ),
                        directorActive = directorState.active,
                        directorPhase = directorState.phase,
                        streamingText = directorState.streamingText,
                        lastPromptTokens = directorState.lastPromptTokens,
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
            stores.workers.workers.collect { workers ->
                _uiState.update {
                    it.copy(workers = workers, workerNodeIds = stores.workers.workerNodeIds())
                }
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
            stores.settings.observeWallpaper().collect { wallpaper ->
                _uiState.update {
                    it.copy(
                        wallpaper = wallpaper,
                        customWallpaperAvailable = container.hasCustomWallpaper(),
                    )
                }
            }
        }
    }

    fun onDraftChange(value: String) {
        _uiState.update { it.copy(draft = value) }
        savedStateHandle[KEY_DRAFT] = value
    }

    fun sendDraft() {
        val state = _uiState.value
        val text = state.draft.trim()
        if (text.isEmpty()) return
        if (state.providerKeyPresent[state.agentSettings.model.providerId] != true) {
            setMessage(UiText(R.string.error_no_api_key))
            return
        }
        _uiState.update { it.copy(draft = "") }
        savedStateHandle[KEY_DRAFT] = ""
        viewModelScope.launch {
            val result = container.sendPrompt(text)
            if (result.isFailure) {
                val message = uiErrorText(result.exceptionOrNull())
                _uiState.update { current ->
                    if (current.draft.isBlank()) {
                        savedStateHandle[KEY_DRAFT] = text
                        current.copy(draft = text, message = message)
                    } else {
                        current.copy(message = message)
                    }
                }
            }
        }
    }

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

    fun navigate(route: AppRoute) {
        val state = _uiState.value
        val previousRoute = state.route
        val wasProviderRoute = previousRoute.isProviderRoute()
        val isProviderRoute = route.isProviderRoute()
        val leavingProviders = wasProviderRoute && !isProviderRoute
        // Provider detail can be opened from Models, Agent, or the model picker; remember Back origin.
        val existingProviderParent = savedStateHandle.get<String>(KEY_PROVIDER_PARENT)
        val providerParent = when {
            route is AppRoute.ProviderDetail -> when (previousRoute) {
                AppRoute.LargeModels, is AppRoute.ProviderDetail ->
                    existingProviderParent ?: RouteCodec.encode(AppRoute.LargeModels)
                AppRoute.Agent, AppRoute.AgentModel -> RouteCodec.encode(previousRoute)
                else -> RouteCodec.encode(AppRoute.LargeModels)
            }
            else -> null
        }
        if (providerParent != null) {
            savedStateHandle[KEY_PROVIDER_PARENT] = providerParent
        } else if (route !is AppRoute.ProviderDetail) {
            savedStateHandle.remove<String>(KEY_PROVIDER_PARENT)
        }
        if (route is AppRoute.ChildAgentDetail) {
            savedStateHandle[KEY_CHILD_AGENT_PARENT] = RouteCodec.childAgentOriginFor(
                previousRoute,
                savedStateHandle.get<String>(KEY_CHILD_AGENT_PARENT),
            )
        } else {
            savedStateHandle.remove<String>(KEY_CHILD_AGENT_PARENT)
        }
        if (route !is AppRoute.ChildAgentDetail) {
            childAgents.cancelDetail()
        }
        _uiState.update {
            it.copy(
                route = route,
                childAgentDetail = if (route is AppRoute.ChildAgentDetail) it.childAgentDetail else null,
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
                providerKeyLoaded = if (leavingProviders) emptyMap() else it.providerKeyLoaded,
                providerKeysLoadedReady = if (leavingProviders) false else it.providerKeysLoadedReady,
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

    fun selectWallpaper(id: String) = wallpaper.select(id)

    fun importWallpaper(uri: Uri) = wallpaper.import(uri)

    fun notifyWallpaperPickerError() = wallpaper.notifyPickerError()

    private fun AppRoute.isProviderRoute(): Boolean =
        this == AppRoute.LargeModels || this is AppRoute.ProviderDetail

    private fun maybeRefreshRoute(route: AppRoute) {
        val sync = container.sync ?: return
        sync.watchWorker((route as? AppRoute.WorkerDetail)?.workerId)
        if (_uiState.value.pairedNodes.isEmpty()) return
        if (route == AppRoute.Node || route == AppRoute.Agents || route == AppRoute.ChildAgents ||
            route is AppRoute.ChildAgentGroup || route is AppRoute.WorkerDetail
        ) {
            viewModelScope.launch { sync.refreshNow() }
        }
    }

    fun back(): Boolean {
        val current = _uiState.value.route
        val parent = when (current) {
            is AppRoute.ProviderDetail -> savedStateHandle.get<String>(KEY_PROVIDER_PARENT)
                ?.let { RouteCodec.decode(it) } ?: RouteCodec.parent(current)
            is AppRoute.ChildAgentDetail -> RouteCodec.childAgentBackParent(
                savedStateHandle.get<String>(KEY_CHILD_AGENT_PARENT),
            )
            else -> RouteCodec.parent(current)
        } ?: return false
        navigate(parent)
        return true
    }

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
                savedStateHandle.keys()
                    .filter { it.startsWith("pending_steer:") || it.startsWith("pending_abort:") }
                    .forEach { savedStateHandle.remove<String>(it) }
                val director = container.director
                val sync = container.sync
                if (director != null && sync != null) attachCollectors(director, sync)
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
        childAgents.cancelDetail()
        container.sync?.watchWorker(null)
        super.onCleared()
    }

    companion object {
        const val KEY_ROUTE = "route"
        const val KEY_DRAFT = "draft"
        private const val KEY_PROVIDER_PARENT = "provider_parent"
        private const val KEY_CHILD_AGENT_PARENT = "child_agent_parent"
    }
}
