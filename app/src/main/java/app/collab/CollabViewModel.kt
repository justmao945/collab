package app.collab

import android.app.Application
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.viewModelScope
import app.collab.director.DirectorEngine
import app.collab.model.ModelWriteRequest
import app.collab.model.NodeLimits
import app.collab.model.ProfileWriteRequest
import app.collab.model.ProjectWriteRequest
import app.collab.net.NodeException
import app.collab.net.NodeTransportException
import app.collab.net.QrFormatException
import app.collab.net.QrPayloadParser
import app.collab.net.NodeSyncController
import app.collab.provider.ProviderCatalog
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicLong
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
    private val intentLock = Any()
    private val providerUsageLoadSeq = AtomicLong()
    private val providerUsageLoadTokens = ConcurrentHashMap<String, Long>()

    init {
        viewModelScope.launch { openAndAttach() }
        viewModelScope.launch {
            container.taskCancelConfirmation.pending.collect { request ->
                _uiState.update { it.copy(pendingTaskCancel = request) }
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
        if (_uiState.value.route.isProviderRoute()) {
            loadApiKeysForEditing()
        }
        maybeLoadNodeRoute(_uiState.value.route)
    }

    private fun launchCollector(block: suspend () -> Unit) {
        collectorJobs += viewModelScope.launch {
            try {
                block()
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                // The encrypted database may close while this ViewModel is being torn down during a
                // local-data reset; collectors must not crash the process in that window.
            }
        }
    }

    private fun attachCollectors(director: DirectorEngine, sync: NodeSyncController) {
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
            stores.cache.observeWorkers().collect { list ->
                _uiState.update { it.copy(workers = list) }
            }
        }
        launchCollector {
            combine(
                stores.cache.observeProfiles(),
                stores.cache.observeModels(),
                stores.cache.observeProjects(),
            ) { profiles, models, projects -> Triple(profiles, models, projects) }
                .collect { (profiles, models, projects) ->
                    _uiState.update {
                        it.copy(profiles = profiles, models = models, projects = projects)
                    }
                }
        }
        launchCollector {
            combine(
                stores.cache.observePaired(),
                sync.status,
                stores.cache.observeSyncCursor(),
            ) { paired, status, cursor -> Triple(paired, status, cursor) }
                .collect { (paired, status, cursor) ->
                    _uiState.update {
                        it.copy(
                            pairedNode = paired,
                            syncStatus = status,
                            syncCursor = cursor,
                        )
                    }
                }
        }
        launchCollector {
            combine(
                stores.settings.observeAgentSettings(),
                stores.settings.observeProviderKeyPresence(),
            ) { settings, keyPresence -> settings to keyPresence }
                .collect { (settings, keyPresence) ->
                    _uiState.update {
                        it.copy(agentSettings = settings, providerKeyPresent = keyPresence)
                    }
                }
        }
        launchCollector {
            stores.settings.observePairingResetNotice().collect { resetRequired ->
                _uiState.update { it.copy(pairingResetRequired = resetRequired) }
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
                val error = result.exceptionOrNull()
                val message = errorText(error)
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

    fun navigate(route: AppRoute) {
        val state = _uiState.value
        val previousRoute = state.route
        val wasProviderRoute = previousRoute.isProviderRoute()
        val isProviderRoute = route.isProviderRoute()
        val leavingProviders = wasProviderRoute && !isProviderRoute
        // Child agents can be opened from Tasks, Agents, or Agent Node settings. Preserve that
        // sibling origin while moving through the ChildAgents -> ChildProfileEdit stack.
        val existingChildParent = savedStateHandle.get<String>(KEY_CHILD_AGENTS_PARENT)
        val childParent = when {
            route == AppRoute.ChildAgents -> when (previousRoute) {
                AppRoute.Tasks -> RouteCodec.encode(AppRoute.Tasks)
                AppRoute.Agents, AppRoute.Agent -> RouteCodec.encode(AppRoute.Agents)
                AppRoute.Node -> RouteCodec.encode(AppRoute.Node)
                is AppRoute.ChildProfileEdit -> existingChildParent
                else -> null
            }
            route is AppRoute.ChildProfileEdit -> existingChildParent
            else -> null
        }
        if (childParent != null) {
            savedStateHandle[KEY_CHILD_AGENTS_PARENT] = childParent
        } else {
            savedStateHandle.remove<String>(KEY_CHILD_AGENTS_PARENT)
        }
        // Provider detail can be opened from Models, Agent, or the model picker; remember where to
        // return on Back, defaulting to the Models list.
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
        _uiState.update {
            it.copy(
                route = route,
                providerKeyLoaded = if (leavingProviders) emptyMap() else it.providerKeyLoaded,
                providerKeysLoadedReady = if (leavingProviders) false else it.providerKeysLoadedReady,
                providerUsage = if (leavingProviders) emptyMap() else it.providerUsage,
                keyTestStatus = if (leavingProviders) emptyMap() else it.keyTestStatus,
                keyTestRunning = if (leavingProviders) null else it.keyTestRunning,
                pairingOrigin = if (route == AppRoute.PairScanner) null else it.pairingOrigin,
                pairingError = if (route == AppRoute.PairScanner) null else it.pairingError,
            )
        }
        savedStateHandle[KEY_ROUTE] = RouteCodec.encode(route)
        if (isProviderRoute && !wasProviderRoute) {
            loadApiKeysForEditing()
        }
        if (route is AppRoute.ProviderDetail && _uiState.value.providerKeysLoadedReady) {
            loadProviderUsage(route.providerId)
        }
        if (route == AppRoute.ChildAgents || route == AppRoute.ChildProfileEdit(null)) {
            if (state.pairedNode != null) {
                viewModelScope.launch { container.syncNow() }
            }
        }
        maybeLoadNodeRoute(route)
    }

    private fun AppRoute.isProviderRoute(): Boolean =
        this == AppRoute.LargeModels || this is AppRoute.ProviderDetail

    private fun maybeLoadNodeRoute(route: AppRoute) {
        if (_uiState.value.pairedNode == null) return
        when (route) {
            AppRoute.NodeConfig -> loadNodeSettings()
            AppRoute.NodeProjects -> loadNodeProjects()
            is AppRoute.NodeProjectEdit -> if (_uiState.value.nodeProjects.isEmpty()) loadNodeProjects()
            AppRoute.NodeModels -> loadNodeModels()
            is AppRoute.NodeModelEdit -> if (_uiState.value.nodeModels.isEmpty()) loadNodeModels()
            AppRoute.NodeProviders -> loadNodeProviders()
            AppRoute.NodeDevices -> loadNodeDevices()
            AppRoute.NodeLogs -> loadNodeLogs()
            else -> Unit
        }
    }

    fun back(): Boolean {
        val current = _uiState.value.route
        val parent = when {
            current == AppRoute.ChildAgents -> {
                savedStateHandle.get<String>(KEY_CHILD_AGENTS_PARENT)
                    ?.let { RouteCodec.decode(it) }
                    ?: RouteCodec.parent(current)
            }
            current is AppRoute.ProviderDetail -> {
                savedStateHandle.get<String>(KEY_PROVIDER_PARENT)
                    ?.let { RouteCodec.decode(it) }
                    ?: RouteCodec.parent(current)
            }
            else -> RouteCodec.parent(current)
        } ?: return false
        navigate(parent)
        return true
    }

    fun consumeMessage() {
        _uiState.update { it.copy(message = null) }
    }

    fun loadApiKeysForEditing() {
        viewModelScope.launch {
            val loaded = ProviderCatalog.providers.mapNotNull { provider ->
                container.readApiKey(provider.id)?.let { key -> provider.id to key }
            }.toMap()
            _uiState.update { it.copy(providerKeyLoaded = loaded, providerKeysLoadedReady = true) }
            val route = _uiState.value.route
            if (route is AppRoute.ProviderDetail) loadProviderUsage(route.providerId)
        }
    }

    fun loadProviderUsage(providerId: String) {
        val provider = runCatching { ProviderCatalog.require(providerId) }.getOrNull() ?: return
        val loadToken = providerUsageLoadSeq.incrementAndGet()
        providerUsageLoadTokens[provider.id] = loadToken
        _uiState.update {
            it.copy(providerUsage = it.providerUsage + (provider.id to ProviderUsageState.Loading))
        }
        viewModelScope.launch {
            val result = container.fetchProviderUsage(provider.id)
            _uiState.update { current ->
                if (providerUsageLoadTokens[provider.id] != loadToken) {
                    return@update current
                }
                if (current.route != AppRoute.ProviderDetail(provider.id)) {
                    return@update current
                }
                val error = result.exceptionOrNull()
                val state = when {
                    result.isSuccess -> ProviderUsageState.Ready(result.getOrThrow())
                    error is ClientError && error.code == "missing_api_key" ->
                        ProviderUsageState.NotConfigured
                    else -> ProviderUsageState.Error
                }
                current.copy(providerUsage = current.providerUsage + (provider.id to state))
            }
        }
    }

    fun saveApiKey(providerId: String, input: String) {
        val clean = input.trim()
        if (clean.isEmpty()) {
            setMessage(UiText(R.string.provider_key_required))
            return
        }
        viewModelScope.launch {
            val result = container.saveApiKey(clean, providerId)
            if (result.isSuccess) {
                val key = container.readApiKey(providerId)
                _uiState.update {
                    it.copy(
                        providerKeyLoaded = if (key != null) {
                            it.providerKeyLoaded + (providerId to key)
                        } else {
                            it.providerKeyLoaded - providerId
                        },
                        providerKeysLoadedReady = true,
                    )
                }
                loadProviderUsage(providerId)
                setMessage(UiText(R.string.provider_key_saved))
            } else {
                setMessage(errorText(result.exceptionOrNull()))
            }
        }
    }

    fun clearApiKey(providerId: String) {
        viewModelScope.launch {
            val result = container.clearApiKey(providerId)
            if (result.isSuccess) {
                providerUsageLoadTokens.remove(providerId)
                _uiState.update {
                    it.copy(
                        providerKeyLoaded = it.providerKeyLoaded - providerId,
                        providerKeysLoadedReady = true,
                        providerUsage = it.providerUsage + (providerId to ProviderUsageState.NotConfigured),
                        keyTestStatus = it.keyTestStatus - providerId,
                    )
                }
                setMessage(UiText(R.string.provider_key_cleared))
            } else {
                setMessage(errorText(result.exceptionOrNull()))
            }
        }
    }

    fun testApiKey(providerId: String, input: String) {
        _uiState.update {
            it.copy(keyTestRunning = providerId, keyTestStatus = it.keyTestStatus - providerId)
        }
        viewModelScope.launch {
            val result = container.testApiKey(providerId, input)
            _uiState.update { current ->
                val error = result.exceptionOrNull()
                val status = if (result.isSuccess) {
                    UiText(R.string.provider_test_success)
                } else if (error is ClientError && error.code == "missing_api_key") {
                    UiText(R.string.provider_test_no_key)
                } else {
                    val detail = error?.message?.take(200).orEmpty()
                    UiText(R.string.provider_test_failed, listOf(detail))
                }
                current.copy(
                    keyTestRunning = if (current.keyTestRunning == providerId) null else current.keyTestRunning,
                    keyTestStatus = current.keyTestStatus + (providerId to status),
                )
            }
        }
    }

    fun saveAgentSettings(
        providerId: String,
        modelId: String,
        effort: String,
        thresholdPercent: Int,
        onResult: (Result<Unit>) -> Unit = {},
    ) {
        viewModelScope.launch {
            val result = container.saveAgentSettings(providerId, modelId, effort, thresholdPercent)
            onResult(result)
        }
    }

    fun resetModelContext() {
        viewModelScope.launch {
            val result = container.resetModelContext()
            if (result.isSuccess) setMessage(UiText(R.string.agent_reset_done)) else setMessage(errorText(result.exceptionOrNull()))
        }
    }

    fun pairWithQr(raw: String) {
        if (_uiState.value.pairing) return
        val scannedOrigin = runCatching { QrPayloadParser.parse(raw).origin }.getOrNull()
        _uiState.update { it.copy(pairing = true, pairingOrigin = scannedOrigin, pairingError = null) }
        viewModelScope.launch {
            val result = container.pair(raw)
            if (result.isSuccess) {
                val paired = result.getOrThrow()
                _uiState.update {
                    it.copy(
                        pairing = false,
                        pairingError = null,
                        nodeSettings = null,
                        nodeProjects = emptyList(),
                        nodeModels = emptyList(),
                        nodeProviders = emptyList(),
                        nodeDevices = emptyList(),
                        nodeLogs = emptyList(),
                        message = UiText(R.string.node_pair_success, listOf(paired.nodeName)),
                    )
                }
                navigate(AppRoute.Node)
            } else {
                val error = result.exceptionOrNull()
                val pairingError = if (error is ClientError) {
                    errorText(error)
                } else {
                    UiText(
                        R.string.node_pair_failed,
                        listOf(error?.message?.take(200).orEmpty()),
                    )
                }
                _uiState.update { it.copy(pairing = false, pairingError = pairingError) }
            }
        }
    }

    fun revokePairing() {
        viewModelScope.launch {
            val result = container.revokePairing()
            if (result.isSuccess) {
                _uiState.update {
                    it.copy(
                        profiles = emptyList(),
                        workers = emptyList(),
                        models = emptyList(),
                        projects = emptyList(),
                        nodeSettings = null,
                        nodeProjects = emptyList(),
                        nodeModels = emptyList(),
                        nodeProviders = emptyList(),
                        nodeDevices = emptyList(),
                        nodeLogs = emptyList(),
                    )
                }
                setMessage(UiText(R.string.node_revoke_done))
            } else {
                setMessage(errorText(result.exceptionOrNull()))
            }
        }
    }

    fun syncNow() {
        viewModelScope.launch {
            val result = container.syncNow()
            if (result.isSuccess) {
                setMessage(UiText(R.string.node_synced))
            } else {
                val error = result.exceptionOrNull()
                setMessage(
                    if (error is ClientError || error?.message == "Not paired") {
                        errorText(error)
                    } else {
                        UiText(
                            R.string.node_sync_failed,
                            listOf(error?.message?.take(200).orEmpty()),
                        )
                    },
                )
            }
        }
    }

    fun onSteerDraftChanged(workerId: String, draft: String) {
        synchronized(intentLock) {
            val pending = pendingSteer(workerId) ?: return
            if (pending.second != draft) {
                savedStateHandle.remove<String>(pendingSteerKey(workerId))
            }
        }
    }

    fun steerWorker(workerId: String, message: String, onResult: (Boolean) -> Unit = {}) {
        val clean = message.trim()
        if (clean.isEmpty()) {
            onResult(false)
            return
        }
        // Same pending draft + payload retries reuse the stored intent/requestId; editing starts a
        // new intent and a definitive result clears it.
        val intentKey = synchronized(intentLock) {
            val pending = pendingSteer(workerId)
            if (pending != null && pending.second == clean) {
                pending.first
            } else {
                UUID.randomUUID().toString().also {
                    savedStateHandle[pendingSteerKey(workerId)] = "$it\n$clean"
                }
            }
        }
        viewModelScope.launch {
            val result = container.steerWorker(workerId, clean, intentKey)
            val error = result.exceptionOrNull()
            if (result.isSuccess || error !is NodeTransportException) {
                clearPendingSteer(workerId, intentKey)
            }
            if (result.isSuccess) {
                setMessage(UiText(R.string.worker_steer_sent))
            } else {
                setMessage(errorText(error))
            }
            onResult(result.isSuccess)
        }
    }

    fun abortWorker(workerId: String, onResult: (Boolean) -> Unit = {}) {
        val intentKey = synchronized(intentLock) {
            savedStateHandle.get<String>(pendingAbortKey(workerId))
                ?: UUID.randomUUID().toString().also {
                    savedStateHandle[pendingAbortKey(workerId)] = it
                }
        }
        viewModelScope.launch {
            val result = container.abortWorker(workerId, intentKey)
            val error = result.exceptionOrNull()
            if (result.isSuccess || error !is NodeTransportException) {
                synchronized(intentLock) {
                    if (savedStateHandle.get<String>(pendingAbortKey(workerId)) == intentKey) {
                        savedStateHandle.remove<String>(pendingAbortKey(workerId))
                    }
                }
            }
            if (result.isSuccess) {
                setMessage(UiText(R.string.worker_abort_sent))
            } else {
                setMessage(errorText(error))
            }
            onResult(result.isSuccess)
        }
    }

    private fun pendingSteerKey(workerId: String): String = "pending_steer:$workerId"

    private fun pendingAbortKey(workerId: String): String = "pending_abort:$workerId"

    private fun pendingSteer(workerId: String): Pair<String, String>? {
        val raw = savedStateHandle.get<String>(pendingSteerKey(workerId)) ?: return null
        val separator = raw.indexOf('\n')
        if (separator <= 0) return null
        return raw.substring(0, separator) to raw.substring(separator + 1)
    }

    private fun clearPendingSteer(workerId: String, intentKey: String) {
        synchronized(intentLock) {
            if (pendingSteer(workerId)?.first == intentKey) {
                savedStateHandle.remove<String>(pendingSteerKey(workerId))
            }
        }
    }

    fun saveProfile(
        profileId: String?,
        draft: ProfileWriteRequest,
        onSaved: () -> Unit = {},
    ) {
        viewModelScope.launch {
            val result = container.saveProfile(profileId, draft)
            if (result.isSuccess) {
                setMessage(UiText(R.string.child_profile_saved))
                onSaved()
            } else {
                val error = result.exceptionOrNull()
                if (error is NodeException && error.code == "revision_conflict") {
                    setMessage(UiText(R.string.child_profile_conflict))
                    container.syncNow()
                } else {
                    setMessage(errorText(error))
                }
            }
        }
    }

    fun archiveProfile(profileId: String, revision: Int, onArchived: () -> Unit = {}) {
        viewModelScope.launch {
            val result = container.archiveProfile(profileId, revision)
            if (result.isSuccess) {
                setMessage(UiText(R.string.child_profile_archived))
                onArchived()
            } else {
                val error = result.exceptionOrNull()
                if (error is NodeException && error.code == "revision_conflict") {
                    setMessage(UiText(R.string.child_profile_conflict))
                    container.syncNow()
                } else {
                    setMessage(errorText(error))
                }
            }
        }
    }

    fun loadNodeSettings() {
        if (_uiState.value.pairedNode == null) return
        _uiState.update { it.copy(nodeSettingsLoading = true) }
        viewModelScope.launch {
            val result = container.fetchNodeSettings()
            if (result.isSuccess) {
                _uiState.update {
                    it.copy(nodeSettings = result.getOrThrow(), nodeSettingsLoading = false)
                }
            } else {
                _uiState.update { it.copy(nodeSettingsLoading = false) }
                setMessage(errorText(result.exceptionOrNull()))
            }
        }
    }

    fun saveNodeSettings(
        nodeName: String,
        publicOrigin: String,
        limits: NodeLimits,
        onSaved: () -> Unit = {},
    ) {
        val revision = _uiState.value.nodeSettings?.revision ?: return
        viewModelScope.launch {
            val result = container.saveNodeSettings(nodeName, publicOrigin, limits, revision)
            if (result.isSuccess) {
                val saved = result.getOrThrow()
                _uiState.update { state ->
                    state.copy(
                        nodeSettings = saved,
                        pairedNode = state.pairedNode?.copy(nodeName = saved.nodeName)
                            ?: state.pairedNode,
                    )
                }
                setMessage(UiText(R.string.node_settings_saved))
                onSaved()
            } else {
                val error = result.exceptionOrNull()
                if (error is NodeException && error.code == "revision_conflict") {
                    setMessage(UiText(R.string.node_revision_conflict))
                    loadNodeSettings()
                } else {
                    setMessage(errorText(error))
                }
            }
        }
    }

    fun loadNodeProjects() {
        if (_uiState.value.pairedNode == null) return
        _uiState.update { it.copy(nodeProjectsLoading = true) }
        viewModelScope.launch {
            val result = container.fetchNodeProjects()
            if (result.isSuccess) {
                _uiState.update {
                    it.copy(nodeProjects = result.getOrThrow(), nodeProjectsLoading = false)
                }
            } else {
                _uiState.update { it.copy(nodeProjectsLoading = false) }
                setMessage(errorText(result.exceptionOrNull()))
            }
        }
    }

    fun saveNodeProject(
        projectId: String?,
        draft: ProjectWriteRequest,
        onSaved: () -> Unit = {},
    ) {
        viewModelScope.launch {
            val result = container.saveNodeProject(projectId, draft)
            if (result.isSuccess) {
                val saved = result.getOrThrow()
                _uiState.update { state ->
                    val exists = state.nodeProjects.any { it.id == saved.id }
                    state.copy(
                        nodeProjects = if (exists) {
                            state.nodeProjects.map { if (it.id == saved.id) saved else it }
                        } else {
                            state.nodeProjects + saved
                        },
                    )
                }
                setMessage(UiText(R.string.node_project_saved))
                onSaved()
                container.syncNow()
            } else {
                val error = result.exceptionOrNull()
                if (error is NodeException && error.code == "revision_conflict") {
                    setMessage(UiText(R.string.node_revision_conflict))
                    loadNodeProjects()
                } else {
                    setMessage(errorText(error))
                }
            }
        }
    }

    fun deleteNodeProject(
        projectId: String,
        revision: Int,
        onDeleted: () -> Unit = {},
    ) {
        viewModelScope.launch {
            val result = container.deleteNodeProject(projectId, revision)
            if (result.isSuccess) {
                _uiState.update { state ->
                    state.copy(nodeProjects = state.nodeProjects.filterNot { it.id == projectId })
                }
                setMessage(UiText(R.string.node_project_deleted))
                onDeleted()
                container.syncNow()
            } else {
                val error = result.exceptionOrNull()
                if (error is NodeException && error.code == "revision_conflict") {
                    setMessage(UiText(R.string.node_revision_conflict))
                    loadNodeProjects()
                } else {
                    setMessage(errorText(error))
                }
            }
        }
    }

    fun loadNodeModels() {
        if (_uiState.value.pairedNode == null) return
        _uiState.update { it.copy(nodeModelsLoading = true) }
        viewModelScope.launch {
            val result = container.fetchNodeModels()
            if (result.isSuccess) {
                _uiState.update {
                    it.copy(nodeModels = result.getOrThrow(), nodeModelsLoading = false)
                }
            } else {
                _uiState.update { it.copy(nodeModelsLoading = false) }
                setMessage(errorText(result.exceptionOrNull()))
            }
        }
    }

    fun saveNodeModel(
        alias: String?,
        draft: ModelWriteRequest,
        onSaved: () -> Unit = {},
    ) {
        viewModelScope.launch {
            val result = container.saveNodeModel(alias, draft)
            if (result.isSuccess) {
                val saved = result.getOrThrow()
                _uiState.update { state ->
                    val exists = state.nodeModels.any { it.alias == saved.alias }
                    state.copy(
                        nodeModels = if (exists) {
                            state.nodeModels.map { if (it.alias == saved.alias) saved else it }
                        } else {
                            state.nodeModels + saved
                        },
                    )
                }
                setMessage(UiText(R.string.node_model_saved))
                onSaved()
                container.syncNow()
            } else {
                val error = result.exceptionOrNull()
                if (error is NodeException && error.code == "revision_conflict") {
                    setMessage(UiText(R.string.node_revision_conflict))
                    loadNodeModels()
                } else {
                    setMessage(errorText(error))
                }
            }
        }
    }

    fun deleteNodeModel(
        alias: String,
        revision: Int,
        onDeleted: () -> Unit = {},
    ) {
        viewModelScope.launch {
            val result = container.deleteNodeModel(alias, revision)
            if (result.isSuccess) {
                _uiState.update { state ->
                    state.copy(nodeModels = state.nodeModels.filterNot { it.alias == alias })
                }
                setMessage(UiText(R.string.node_model_deleted))
                onDeleted()
                container.syncNow()
            } else {
                val error = result.exceptionOrNull()
                if (error is NodeException && error.code == "revision_conflict") {
                    setMessage(UiText(R.string.node_revision_conflict))
                    loadNodeModels()
                } else {
                    setMessage(errorText(error))
                }
            }
        }
    }

    fun loadNodeProviders() {
        if (_uiState.value.pairedNode == null) return
        _uiState.update { it.copy(nodeProvidersLoading = true) }
        viewModelScope.launch {
            val result = container.fetchNodeProviders()
            if (result.isSuccess) {
                _uiState.update {
                    it.copy(nodeProviders = result.getOrThrow(), nodeProvidersLoading = false)
                }
            } else {
                _uiState.update { it.copy(nodeProvidersLoading = false) }
                setMessage(errorText(result.exceptionOrNull()))
            }
        }
    }

    fun saveNodeProviderKey(
        providerId: String,
        rawKey: String,
        onSaved: () -> Unit = {},
    ) {
        val clean = rawKey.trim()
        if (clean.isEmpty()) {
            setMessage(UiText(R.string.node_provider_key_required))
            return
        }
        viewModelScope.launch {
            val result = container.setNodeProviderKey(providerId, clean)
            if (result.isSuccess) {
                val saved = result.getOrThrow()
                _uiState.update { state ->
                    state.copy(
                        nodeProviders = state.nodeProviders.map {
                            if (it.id == saved.id) saved else it
                        },
                    )
                }
                setMessage(UiText(R.string.node_provider_key_saved))
                onSaved()
            } else {
                setMessage(errorText(result.exceptionOrNull()))
            }
        }
    }

    fun clearNodeProviderKey(
        providerId: String,
        onCleared: () -> Unit = {},
    ) {
        viewModelScope.launch {
            val result = container.clearNodeProviderKey(providerId)
            if (result.isSuccess) {
                val cleared = result.getOrThrow()
                _uiState.update { state ->
                    state.copy(
                        nodeProviders = state.nodeProviders.map {
                            if (it.id == cleared.id) cleared else it
                        },
                    )
                }
                setMessage(UiText(R.string.node_provider_key_cleared))
                onCleared()
            } else {
                setMessage(errorText(result.exceptionOrNull()))
            }
        }
    }

    fun loadNodeDevices() {
        if (_uiState.value.pairedNode == null) return
        _uiState.update { it.copy(nodeDevicesLoading = true) }
        viewModelScope.launch {
            val result = container.fetchNodeDevices()
            if (result.isSuccess) {
                _uiState.update {
                    it.copy(nodeDevices = result.getOrThrow(), nodeDevicesLoading = false)
                }
            } else {
                _uiState.update { it.copy(nodeDevicesLoading = false) }
                setMessage(errorText(result.exceptionOrNull()))
            }
        }
    }

    fun loadNodeLogs() {
        if (_uiState.value.pairedNode == null) return
        _uiState.update { it.copy(nodeLogsLoading = true) }
        viewModelScope.launch {
            val result = container.fetchNodeLogs()
            if (result.isSuccess) {
                _uiState.update {
                    it.copy(nodeLogs = result.getOrThrow(), nodeLogsLoading = false)
                }
            } else {
                _uiState.update { it.copy(nodeLogsLoading = false) }
                setMessage(errorText(result.exceptionOrNull()))
            }
        }
    }

    fun resetLocalData() {
        viewModelScope.launch {
            collectorJobs.forEach { it.cancel() }
            collectorJobs.clear()
            _uiState.update {
                it.copy(
                    loading = true,
                    databaseFailure = null,
                    providerKeyLoaded = emptyMap(),
                    providerKeysLoadedReady = false,
                    providerUsage = emptyMap(),
                    keyTestRunning = null,
                    keyTestStatus = emptyMap(),
                )
            }
            val opened = container.resetLocalData()
            if (opened) {
                _uiState.update {
                    it.copy(
                        loading = false,
                        databaseFailure = null,
                        timeline = emptyList(),
                        todo = emptyList(),
                        workers = emptyList(),
                        profiles = emptyList(),
                        models = emptyList(),
                        projects = emptyList(),
                        pairedNode = null,
                        nodeSettings = null,
                        nodeProjects = emptyList(),
                        nodeModels = emptyList(),
                        nodeProviders = emptyList(),
                        nodeDevices = emptyList(),
                        nodeLogs = emptyList(),
                        pairingOrigin = null,
                        pairingResetRequired = false,
                        pendingTaskCancel = null,
                        draft = "",
                    )
                }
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

    private fun errorText(error: Throwable?): UiText = when (error) {
        null -> UiText(R.string.error_request_failed, listOf(""))
        is ClientError -> when (error.code) {
            "missing_api_key" -> UiText(R.string.error_no_api_key)
            "not_paired" -> UiText(R.string.error_not_paired)
            "invalid_qr" -> UiText(R.string.node_pair_invalid_qr)
            else -> UiText(R.string.error_request_failed, listOf(error.message.take(200)))
        }
        is QrFormatException -> UiText(R.string.node_pair_invalid_qr)
        is CancellationException -> UiText(R.string.error_request_failed, listOf(""))
        is IllegalArgumentException -> {
            val message = error.message.orEmpty()
            when {
                message.contains("Message is too long", ignoreCase = true) ->
                    UiText(R.string.error_message_too_long)
                message.contains("Unsupported thinking effort", ignoreCase = true) ->
                    UiText(R.string.error_unsupported_effort)
                else -> UiText(R.string.error_request_failed, listOf(message.take(200)))
            }
        }
        is IllegalStateException -> if (error.message == "Not paired") {
            UiText(R.string.error_not_paired)
        } else {
            UiText(R.string.error_request_failed, listOf(error.message?.take(200).orEmpty()))
        }
        else -> UiText(
            R.string.error_request_failed,
            listOf(error.message?.take(200)?.ifBlank { error.javaClass.simpleName } ?: error.javaClass.simpleName),
        )
    }

    override fun onCleared() {
        collectorJobs.forEach { it.cancel() }
        collectorJobs.clear()
        super.onCleared()
    }

    companion object {
        const val KEY_ROUTE = "route"
        const val KEY_DRAFT = "draft"
        private const val KEY_CHILD_AGENTS_PARENT = "child_agents_parent"
        private const val KEY_PROVIDER_PARENT = "provider_parent"
    }
}
