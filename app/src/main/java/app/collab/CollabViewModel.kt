package app.collab

import android.app.Application
import android.net.Uri
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.viewModelScope
import app.collab.data.DocumentConflictException
import app.collab.data.DocumentNotFoundException
import app.collab.db.DocumentEntity
import app.collab.director.DirectorEngine
import app.collab.model.ProfileWriteRequest
import app.collab.net.ServerException
import app.collab.net.ServerTransportException
import app.collab.net.QrFormatException
import app.collab.net.QrPayloadParser
import app.collab.net.ServerSyncController
import java.util.UUID
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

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
        if (_uiState.value.route == AppRoute.LargeModels) {
            loadApiKeyForEditing()
        }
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

    private fun attachCollectors(director: DirectorEngine, sync: ServerSyncController) {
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
                            streamingReasoning = directorState.streamingReasoning,
                        ),
                        directorRunning = directorState.running,
                        streamingText = directorState.streamingText,
                        streamingReasoning = directorState.streamingReasoning,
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
            stores.documents.observeAll().collect { list ->
                _uiState.update { it.copy(documents = list, documentsLoaded = true) }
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
                            pairedServer = paired,
                            syncStatus = status,
                            syncCursor = cursor,
                        )
                    }
                }
        }
        launchCollector {
            combine(
                stores.settings.observeAgentSettings(),
                stores.settings.observeKimiKeyPresent(),
            ) { settings, keyPresent -> settings to keyPresent }
                .collect { (settings, keyPresent) ->
                    _uiState.update {
                        it.copy(agentSettings = settings, kimiKeyPresent = keyPresent)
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
        if (text.isEmpty() || state.directorRunning) return
        if (!state.kimiKeyPresent) {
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

    fun stopDirector() {
        container.stopDirector()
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
        val leavingLargeModels = state.route == AppRoute.LargeModels && route != AppRoute.LargeModels
        // Child agents can be opened from Tasks or from Agent settings. Preserve that sibling
        // origin while moving through the ChildAgents -> ChildProfileEdit stack.
        val existingChildParent = savedStateHandle.get<String>(KEY_CHILD_AGENTS_PARENT)
        val childParent = when {
            route == AppRoute.ChildAgents -> when (previousRoute) {
                AppRoute.Tasks -> RouteCodec.encode(AppRoute.Tasks)
                AppRoute.Agent -> RouteCodec.encode(AppRoute.Agent)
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
        _uiState.update {
            it.copy(
                route = route,
                kimiKeyLoaded = if (leavingLargeModels) null else it.kimiKeyLoaded,
                kimiKeyLoadedReady = if (leavingLargeModels) false else it.kimiKeyLoadedReady,
                kimiTestStatus = if (leavingLargeModels) null else it.kimiTestStatus,
                pairingOrigin = if (route == AppRoute.PairScanner) null else it.pairingOrigin,
                pairingError = if (route == AppRoute.PairScanner) null else it.pairingError,
            )
        }
        savedStateHandle[KEY_ROUTE] = RouteCodec.encode(route)
        if (route == AppRoute.LargeModels) {
            if (state.route != AppRoute.LargeModels) loadApiKeyForEditing()
        }
        if (route == AppRoute.ChildAgents || route == AppRoute.ChildProfileEdit(null)) {
            if (state.pairedServer != null) {
                viewModelScope.launch { container.syncNow() }
            }
        }
    }

    fun back(): Boolean {
        val current = _uiState.value.route
        val parent = if (current == AppRoute.ChildAgents) {
            savedStateHandle.get<String>(KEY_CHILD_AGENTS_PARENT)
                ?.let { RouteCodec.decode(it) }
                ?: RouteCodec.parent(current)
                ?: return false
        } else {
            RouteCodec.parent(current) ?: return false
        }
        navigate(parent)
        return true
    }

    fun consumeMessage() {
        _uiState.update { it.copy(message = null) }
    }

    fun loadApiKeyForEditing() {
        viewModelScope.launch {
            val key = container.readApiKey()
            _uiState.update { it.copy(kimiKeyLoaded = key, kimiKeyLoadedReady = true) }
        }
    }

    fun saveApiKey(input: String) {
        val clean = input.trim()
        if (clean.isEmpty()) {
            setMessage(UiText(R.string.kimi_key_required))
            return
        }
        viewModelScope.launch {
            val result = container.saveApiKey(clean)
            if (result.isSuccess) {
                val key = container.readApiKey()
                _uiState.update { it.copy(kimiKeyLoaded = key, kimiKeyLoadedReady = true) }
                setMessage(UiText(R.string.kimi_key_saved))
            } else {
                setMessage(errorText(result.exceptionOrNull()))
            }
        }
    }

    fun clearApiKey() {
        viewModelScope.launch {
            val result = container.clearApiKey()
            if (result.isSuccess) {
                _uiState.update {
                    it.copy(kimiKeyLoaded = null, kimiKeyLoadedReady = true, kimiTestStatus = null)
                }
                setMessage(UiText(R.string.kimi_key_cleared))
            } else {
                setMessage(errorText(result.exceptionOrNull()))
            }
        }
    }

    fun testApiKey(input: String) {
        _uiState.update { it.copy(kimiTestRunning = true, kimiTestStatus = null) }
        viewModelScope.launch {
            val result = container.testApiKey(input)
            _uiState.update {
                val error = result.exceptionOrNull()
                it.copy(
                    kimiTestRunning = false,
                    kimiTestStatus = if (result.isSuccess) {
                        UiText(R.string.kimi_test_success)
                    } else if (error is ClientError && error.code == "missing_api_key") {
                        UiText(R.string.kimi_test_no_key)
                    } else {
                        val detail = error?.message?.take(200).orEmpty()
                        UiText(R.string.kimi_test_failed, listOf(detail))
                    },
                )
            }
        }
    }

    fun saveAgentSettings(prompt: String, effort: String, thresholdPercent: Int) {
        viewModelScope.launch {
            val result = container.saveAgentSettings(prompt, effort, thresholdPercent)
            if (result.isSuccess) setMessage(UiText(R.string.agent_saved)) else setMessage(errorText(result.exceptionOrNull()))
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
                        message = UiText(R.string.server_pair_success, listOf(paired.serverName)),
                    )
                }
                navigate(AppRoute.Server)
            } else {
                val error = result.exceptionOrNull()
                val pairingError = if (error is ClientError) {
                    errorText(error)
                } else {
                    UiText(
                        R.string.server_pair_failed,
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
                _uiState.update { it.copy(profiles = emptyList(), workers = emptyList(), models = emptyList(), projects = emptyList()) }
                setMessage(UiText(R.string.server_revoke_done))
            } else {
                setMessage(errorText(result.exceptionOrNull()))
            }
        }
    }

    fun syncNow() {
        viewModelScope.launch {
            val result = container.syncNow()
            if (result.isSuccess) {
                setMessage(UiText(R.string.server_synced))
            } else {
                val error = result.exceptionOrNull()
                setMessage(
                    if (error is ClientError || error?.message == "Not paired") {
                        errorText(error)
                    } else {
                        UiText(
                            R.string.server_sync_failed,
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
            if (result.isSuccess || error !is ServerTransportException) {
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
            if (result.isSuccess || error !is ServerTransportException) {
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
                if (error is ServerException && error.code == "revision_conflict") {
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
                if (error is ServerException && error.code == "revision_conflict") {
                    setMessage(UiText(R.string.child_profile_conflict))
                    container.syncNow()
                } else {
                    setMessage(errorText(error))
                }
            }
        }
    }

    fun saveDocument(
        id: String?,
        title: String,
        content: String,
        expectedVersion: Int?,
        onSaved: (DocumentEntity) -> Unit = {},
        onConflict: () -> Unit = {},
    ) {
        viewModelScope.launch {
            val result = if (id == null) {
                container.createDocument(title, content)
            } else {
                container.updateDocument(id, title, content, expectedVersion ?: 0)
            }
            if (result.isSuccess) {
                setMessage(UiText(R.string.document_saved))
                onSaved(result.getOrThrow())
            } else {
                val error = result.exceptionOrNull()
                if (error is DocumentConflictException) onConflict() else setMessage(errorText(error))
            }
        }
    }

    fun deleteDocument(id: String, onDeleted: () -> Unit = {}) {
        viewModelScope.launch {
            val result = container.deleteDocument(id)
            if (result.isSuccess) {
                setMessage(UiText(R.string.document_deleted))
                onDeleted()
            } else {
                setMessage(errorText(result.exceptionOrNull()))
            }
        }
    }

    fun addTodo(text: String) {
        viewModelScope.launch {
            val result = container.addTodo(text)
            if (result.isFailure) setMessage(errorText(result.exceptionOrNull()))
        }
    }

    fun updateTodo(id: String, text: String? = null, done: Boolean? = null) {
        viewModelScope.launch {
            val result = container.updateTodo(id, text, done)
            if (result.isFailure) setMessage(errorText(result.exceptionOrNull()))
        }
    }

    fun deleteTodo(id: String) {
        viewModelScope.launch {
            val result = container.deleteTodo(id)
            if (result.isFailure) setMessage(errorText(result.exceptionOrNull()))
        }
    }

    fun exportMarkdown(uri: Uri, content: String) {
        viewModelScope.launch {
            val result = runCatching {
                withContext(Dispatchers.IO) {
                    val resolver = getApplication<Application>().contentResolver
                    val stream = resolver.openOutputStream(uri)
                        ?: error("Could not open export destination")
                    stream.use { output ->
                        output.write(content.toByteArray(Charsets.UTF_8))
                    }
                }
            }
            if (result.isSuccess) {
                setMessage(UiText(R.string.document_exported))
            } else {
                setMessage(UiText(R.string.document_export_failed))
            }
        }
    }

    fun resetLocalData() {
        viewModelScope.launch {
            collectorJobs.forEach { it.cancel() }
            collectorJobs.clear()
            _uiState.update { it.copy(loading = true, databaseFailure = null, kimiKeyLoaded = null) }
            val opened = container.resetLocalData()
            if (opened) {
                _uiState.update {
                    it.copy(
                        loading = false,
                        databaseFailure = null,
                        timeline = emptyList(),
                        todo = emptyList(),
                        documents = emptyList(),
                        documentsLoaded = false,
                        workers = emptyList(),
                        profiles = emptyList(),
                        models = emptyList(),
                        projects = emptyList(),
                        pairedServer = null,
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
            "invalid_qr" -> UiText(R.string.server_pair_invalid_qr)
            else -> UiText(R.string.error_request_failed, listOf(error.message.take(200)))
        }
        is QrFormatException -> UiText(R.string.server_pair_invalid_qr)
        is DocumentNotFoundException -> UiText(R.string.error_not_found)
        is CancellationException -> UiText(R.string.error_request_failed, listOf(""))
        is IllegalArgumentException -> {
            val message = error.message.orEmpty()
            when {
                message.contains("content is too large", ignoreCase = true) ->
                    UiText(R.string.error_document_content_too_large)
                message.contains("title is too long", ignoreCase = true) ->
                    UiText(R.string.error_document_title_too_long)
                message.contains("To-do text is too long", ignoreCase = true) ->
                    UiText(R.string.error_todo_too_long)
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
    }
}
