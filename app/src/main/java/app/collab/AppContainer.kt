package app.collab

import android.annotation.SuppressLint
import android.app.Application
import android.os.Build
import androidx.annotation.VisibleForTesting
import app.collab.data.ChatStore
import app.collab.data.ContextStore
import app.collab.data.DocumentStore
import app.collab.data.NodeCacheStore
import app.collab.data.SettingsStore
import app.collab.data.TodoStore
import app.collab.data.mergeMutationWorker
import app.collab.db.CollabDatabase
import app.collab.db.CollabDatabaseFactory
import app.collab.db.RoomTransactionRunner
import app.collab.director.DirectorEngine
import app.collab.director.DirectorTools
import app.collab.director.TaskCancelConfirmationCoordinator
import app.collab.model.AgentSettings
import app.collab.model.ChildProfile
import app.collab.model.ModelWriteRequest
import app.collab.model.NodeDevice
import app.collab.model.NodeLimits
import app.collab.model.NodeLogEntry
import app.collab.model.NodeModel
import app.collab.model.NodeProvider
import app.collab.model.NodeSettings
import app.collab.model.NodeSettingsWriteRequest
import app.collab.model.PairedNode
import app.collab.model.ProfileWriteRequest
import app.collab.model.ProjectDetail
import app.collab.model.ProjectWriteRequest
import app.collab.model.WorkerSnapshot
import app.collab.net.DirectorGateway
import app.collab.net.HttpDirectorGateway
import app.collab.net.HttpNodeClient
import app.collab.net.QrFormatException
import app.collab.net.QrPayloadParser
import app.collab.net.NodeConnection
import app.collab.net.NodeGateway
import app.collab.net.NodeSyncController
import app.collab.provider.ModelCatalog
import app.collab.provider.ProviderCatalog
import app.collab.session.DirectorForegroundService
import app.collab.storage.AndroidKeystoreCipher
import app.collab.storage.DbPassphraseStore
import app.collab.storage.SecretBox
import java.io.File
import java.util.UUID
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

class ClientError(val code: String, override val message: String) : Exception(message)

class AppStores(
    val database: CollabDatabase,
    val chat: ChatStore,
    val context: ContextStore,
    val todos: TodoStore,
    val documents: DocumentStore,
    val settings: SettingsStore,
    val cache: NodeCacheStore,
    val tools: DirectorTools,
)

/**
 * Process-wide dependency container. The encrypted Room/SQLCipher database is opened lazily on a
 * background dispatcher. Any key/database failure fails closed (no plaintext fallback) and is
 * surfaced so the UI can offer an explicit native-data reset.
 */
class AppContainer(private val app: Application) {
    private val appJob = SupervisorJob()
    private val appScope = CoroutineScope(appJob + Dispatchers.Default)
    private val openMutex = Mutex()
    /** Serializes interrupt -> persist -> enqueue so rapid sends cannot reorder prompts. */
    private val promptMutex = Mutex()

    @Volatile
    var stores: AppStores? = null
        private set

    @Volatile
    var director: DirectorEngine? = null
        private set

    @Volatile
    var sync: NodeSyncController? = null
        private set

    @Volatile
    var database: CollabDatabase? = null
        private set

    @Volatile
    var lastOpenError: String? = null
        private set

    @Volatile
    private var ready = false

    private var sessionJob: Job? = null
    private var sessionScope: CoroutineScope? = null
    private val appForeground = MutableStateFlow(false)

    /** Updated by Activity lifecycle callbacks; used to avoid background FGS start attempts. */
    fun setAppForeground(value: Boolean) {
        appForeground.value = value
    }

    @VisibleForTesting
    var nodeGateway: NodeGateway = HttpNodeClient.create()

    @VisibleForTesting
    var directorGateway: DirectorGateway = HttpDirectorGateway.create()

    /** Native app-level confirmation bridge for model-initiated task cancellation. */
    val taskCancelConfirmation = TaskCancelConfirmationCoordinator()

    private val clock: () -> Long = System::currentTimeMillis

    suspend fun open(): Boolean = openMutex.withLock { openLocked() }

    private suspend fun openLocked(): Boolean {
        if (ready) return true
        lastOpenError = null
        var db: CollabDatabase? = null
        try {
            val passphraseStore = DbPassphraseStore(
                file = File(app.filesDir, DbPassphraseStore.FILE_NAME),
                cipher = AndroidKeystoreCipher(AndroidKeystoreCipher.DB_PASSPHRASE_KEY_ALIAS),
            )
            val passphrase = passphraseStore.loadOrCreate()
            try {
                db = CollabDatabaseFactory.open(app, passphrase)
                // Force SQLCipher to open/decrypt now so failures surface before UI attaches.
                db.openHelper.writableDatabase
            } finally {
                passphrase.fill(0)
            }
            val tx = RoomTransactionRunner(db)
            val secretBox = SecretBox(
                AndroidKeystoreCipher(AndroidKeystoreCipher.KIMI_API_KEY_ALIAS),
            )
            val settingsStore = SettingsStore(db.settingsDao(), secretBox)
            val chatStore = ChatStore(
                timelineDao = db.timelineDao(),
                pendingPromptDao = db.pendingPromptDao(),
                triggerDao = db.triggerDao(),
                transactions = tx,
                clock = clock,
            )
            val contextStore = ContextStore(db.contextDao(), tx, clock)
            val todoStore = TodoStore(db.todoDao(), clock)
            val documentStore = DocumentStore(db.documentDao(), tx, clock)
            val cacheStore = NodeCacheStore(db, clock)
            val tools = DirectorTools(
                todos = todoStore,
                settings = settingsStore,
                cache = cacheStore,
                gateway = nodeGateway,
                directorGateway = directorGateway,
                chat = chatStore,
                clock = clock,
                cancelConfirmation = taskCancelConfirmation,
            )
            val job = SupervisorJob(appJob)
            val scope = CoroutineScope(job + Dispatchers.Default)
            sessionJob = job
            sessionScope = scope
            val directorEngine = DirectorEngine(
                scope = scope,
                chat = chatStore,
                contextStore = contextStore,
                settings = settingsStore,
                tools = tools,
                gateway = directorGateway,
                clock = clock,
            )
            val syncController = NodeSyncController(
                scope = scope,
                cache = cacheStore,
                gateway = nodeGateway,
                onWorkerTerminal = { worker -> directorEngine.onWorkerCompletion(worker) },
                clock = clock,
            )
            // After a mutation response that could not overwrite an existing cached worker, catch
            // up through the ordered sync channel instead of trusting the HTTP snapshot.
            cacheStore.requestCatchUpCallback = {
                scope.launch { runCatching { syncController.refreshNow() } }
            }
            database = db
            stores = AppStores(
                database = db,
                chat = chatStore,
                context = contextStore,
                todos = todoStore,
                documents = documentStore,
                settings = settingsStore,
                cache = cacheStore,
                tools = tools,
            )
            director = directorEngine
            sync = syncController
            ready = true

            // Foreground service while the Director runs or active workers may wake it. Android 12+
            // forbids starting a foreground service from the background, so a not-yet-running service
            // is only started while an Activity is visible (or once already running); a resumed
            // Activity re-evaluates and starts it. This also avoids blocked background starts.
            scope.launch {
                combine(
                    directorEngine.state.map { it.active }.distinctUntilChanged(),
                    cacheStore.observeActiveWorkerCount().distinctUntilChanged(),
                    appForeground,
                ) { directorActive, activeWorkers, foreground ->
                    Triple(directorActive, activeWorkers > 0, foreground)
                }
                    .distinctUntilChanged()
                    .collectLatest { (directorActive, workersActive, foreground) ->
                        val active = directorActive || workersActive
                        if (!active) {
                            DirectorForegroundService.stop(app)
                        } else if (foreground || DirectorForegroundService.isRunning()) {
                            DirectorForegroundService.start(app)
                        }
                    }
            }
            syncController.start(cacheStore.observePaired())
            directorEngine.startRecovery()
            return true
        } catch (e: Exception) {
            runCatching { db?.close() }
            closeLocked()
            lastOpenError = e.message ?: e.javaClass.simpleName
            return false
        }
    }

    private suspend fun closeLocked() {
        ready = false
        runCatching { director?.stopConsumer() }
        runCatching { sync?.stop() }
        runCatching { taskCancelConfirmation.clear() }
        runCatching { sessionJob?.cancelAndJoin() }
        sessionJob = null
        sessionScope = null
        runCatching { database?.close() }
        database = null
        stores = null
        director = null
        sync = null
        DirectorForegroundService.stop(app)
    }

    /** Explicit fail-closed reset of native collab data only (encrypted DB, key, old shell file). */
    suspend fun resetLocalData(): Boolean = openMutex.withLock {
        closeLocked()
        deleteLocalFilesAndKeys()
        lastOpenError = null
        openLocked()
    }

    private fun deleteLocalFilesAndKeys() {
        val dbFile = app.getDatabasePath(CollabDatabaseFactory.DB_NAME)
        val files = listOf(
            dbFile,
            File(dbFile.path + "-wal"),
            File(dbFile.path + "-shm"),
            File(dbFile.path + "-journal"),
            File(app.filesDir, DbPassphraseStore.FILE_NAME),
            File(app.filesDir, DbPassphraseStore.FILE_NAME + ".tmp"),
            File(app.filesDir, "collab_entries.enc"),
            File(app.filesDir, "collab_entries.enc.tmp"),
            File(app.filesDir, "collab_entries.json"),
        )
        for (file in files) {
            runCatching { if (file.exists()) file.delete() }
        }
        runCatching { AndroidKeystoreCipher.deleteKey(AndroidKeystoreCipher.DB_PASSPHRASE_KEY_ALIAS) }
        runCatching { AndroidKeystoreCipher.deleteKey(AndroidKeystoreCipher.KIMI_API_KEY_ALIAS) }
    }

    @VisibleForTesting
    suspend fun resetForTests(
        node: NodeGateway = HttpNodeClient.create(),
        gateway: DirectorGateway = HttpDirectorGateway.create(),
    ): Boolean = openMutex.withLock {
        closeLocked()
        deleteLocalFilesAndKeys()
        nodeGateway = node
        directorGateway = gateway
        lastOpenError = null
        openLocked()
    }

    @VisibleForTesting
    suspend fun closeForTests() = openMutex.withLock { closeLocked() }

    suspend fun sendPrompt(text: String): Result<String> = runSuspending {
        promptMutex.withLock {
            val stores = requireStores()
            val clean = text.trim()
            if (clean.isEmpty()) throw ClientError("invalid_input", "Message is empty.")
            if (clean.length > MAX_PROMPT_CHARS) throw ClientError("invalid_input", "Message is too long.")
            val agentSettings = stores.settings.getAgentSettings()
            val provider = ProviderCatalog.require(
                ModelCatalog.resolve(agentSettings.providerId, agentSettings.modelId).providerId,
            )
            if (!stores.settings.hasApiKey(provider.id)) {
                throw ClientError("missing_api_key", "No ${provider.name} API key is saved.")
            }
            val engine = director ?: throw ClientError("not_ready", "Director is not ready.")

            // A new user prompt supersedes every older queued/running prompt. Marking queued rows
            // cancelled first makes their already-enqueued triggers harmless; joining the active
            // job then finishes cancellation/context repair before the new user row is inserted.
            stores.chat.listActivePrompts().forEach { prompt ->
                stores.chat.markPromptCancelled(prompt.id)
            }
            engine.interruptCurrent()

            val id = ChatStore.newPromptId()
            stores.chat.appendUserPrompt(id, clean)
            engine.enqueuePrompt(id)
            id
        }
    }

    suspend fun resetModelContext(): Result<Unit> = runSuspending {
        val engine = director ?: throw ClientError("not_ready", "Director is not ready.")
        engine.resetContext()
    }

    suspend fun saveAgentSettings(
        providerId: String,
        modelId: String,
        effort: String,
        thresholdPercent: Int,
    ): Result<Unit> = runSuspending {
        val stores = requireStores()
        val provider = ProviderCatalog.require(providerId)
        val model = ModelCatalog.require(provider.id, modelId)
        if (effort !in model.efforts) {
            throw ClientError("invalid_input", "Unsupported thinking effort.")
        }
        stores.settings.saveAgentSettings(
            AgentSettings(
                providerId = provider.id,
                modelId = model.modelId,
                effort = effort,
                contextThresholdPercent = thresholdPercent,
            ),
        )
    }

    suspend fun saveApiKey(
        rawKey: String,
        providerId: String = ModelCatalog.DEFAULT_PROVIDER_ID,
    ): Result<Unit> = runSuspending {
        val stores = requireStores()
        stores.settings.saveApiKey(rawKey, ProviderCatalog.require(providerId).id)
    }

    suspend fun readApiKey(
        providerId: String = ModelCatalog.DEFAULT_PROVIDER_ID,
    ): String? = runCatching {
        stores?.settings?.readApiKey(ProviderCatalog.require(providerId).id)
    }.getOrNull()

    suspend fun clearApiKey(
        providerId: String = ModelCatalog.DEFAULT_PROVIDER_ID,
    ): Result<Unit> = runSuspending {
        requireStores().settings.clearApiKey(ProviderCatalog.require(providerId).id)
    }

    suspend fun testApiKey(
        providerId: String = ModelCatalog.DEFAULT_PROVIDER_ID,
        candidate: String?,
    ): Result<Unit> {
        val provider = ProviderCatalog.require(providerId)
        val key = candidate?.trim()?.takeIf { it.isNotEmpty() }
            ?: runCatching { stores?.settings?.readApiKey(provider.id) }.getOrNull()
            ?: return Result.failure(ClientError("missing_api_key", "No API key saved."))
        val sessionId = runCatching {
            stores?.settings?.getOrCreateSessionId()
        }.getOrNull() ?: "collab-key-test"
        return try {
            directorGateway.testApiKey(provider.id, key, sessionId)
            Result.success(Unit)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Result.failure(e)
        }
    }

    suspend fun pair(rawQr: String): Result<PairedNode> = runSuspending {
        val stores = requireStores()
        val qr = try {
            QrPayloadParser.parse(rawQr)
        } catch (e: QrFormatException) {
            throw ClientError("invalid_qr", e.message ?: "Invalid pairing QR code.")
        }
        val connection = nodeGateway.pair(qr, deviceName())
        val paired = PairedNode(
            origin = connection.origin,
            nodeName = connection.nodeName,
            deviceId = connection.deviceId,
            token = connection.token,
            pairedAt = clock(),
        )
        stores.cache.savePaired(paired)
        stores.settings.clearPairingResetNotice()
        paired
    }

    suspend fun revokePairing(): Result<Unit> = runSuspending {
        val stores = requireStores()
        stores.cache.clearPaired()
        stores.cache.clearNodeCaches()
    }

    suspend fun syncNow(): Result<Unit> {
        val controller = sync ?: return Result.failure(ClientError("not_ready", "Sync is not ready."))
        return controller.refreshNow()
    }

    suspend fun steerWorker(
        workerId: String,
        message: String,
        intentKey: String? = null,
    ): Result<WorkerSnapshot> = runSuspending {
        val stores = requireStores()
        val clean = message.trim()
        if (clean.isEmpty() || clean.length > MAX_MESSAGE_CHARS) {
            throw ClientError("invalid_input", "Steer message must be 1..8000 characters.")
        }
        val connection = pairedConnection(stores)
        val key = if (intentKey != null) {
            "ui:steer:$workerId:$intentKey"
        } else {
            "ui:steer:$workerId:${UUID.randomUUID()}"
        }
        val requestId = stores.cache.requestIdForKey(key, "worker_steer")
        val worker = nodeGateway.steerWorker(connection, workerId, requestId, clean)
        // HTTP mutation responses never overwrite newer ordered WS/event state.
        val current = stores.cache.mergeMutationWorker(worker)
        stores.chat.upsertWorkerCard(current)
        current
    }

    suspend fun abortWorker(
        workerId: String,
        intentKey: String? = null,
    ): Result<WorkerSnapshot> = runSuspending {
        val stores = requireStores()
        val connection = pairedConnection(stores)
        val key = if (intentKey != null) {
            "ui:cancel:$workerId:$intentKey"
        } else {
            "ui:cancel:$workerId:${UUID.randomUUID()}"
        }
        val requestId = stores.cache.requestIdForKey(key, "worker_abort")
        val worker = nodeGateway.abortWorker(connection, workerId, requestId)
        val current = stores.cache.mergeMutationWorker(worker)
        stores.chat.upsertWorkerCard(current)
        current
    }

    suspend fun saveProfile(
        profileId: String?,
        draft: ProfileWriteRequest,
    ): Result<ChildProfile> = runSuspending {
        val stores = requireStores()
        val connection = pairedConnection(stores)
        val clean = draft.copy(
            name = draft.name.trim(),
            intendedUse = draft.intendedUse.trim(),
            prompt = draft.prompt.trim(),
            modelAlias = draft.modelAlias.trim(),
            effort = draft.effort.trim(),
            slug = draft.slug?.trim()?.takeIf { it.isNotEmpty() },
        )
        if (clean.name.isEmpty() || clean.prompt.isEmpty() || clean.modelAlias.isEmpty()) {
            throw ClientError("invalid_input", "Name, prompt and model are required.")
        }
        val saved = if (profileId == null) {
            nodeGateway.createProfile(connection, clean.copy(id = null, revision = null))
        } else {
            val revision = clean.revision ?: stores.cache.getProfile(profileId)?.revision ?: 0
            nodeGateway.updateProfile(
                connection,
                profileId,
                clean.copy(id = profileId, revision = revision),
            )
        }
        stores.cache.upsertProfile(saved)
        saved
    }

    suspend fun archiveProfile(profileId: String, revision: Int): Result<ChildProfile> =
        runSuspending {
            val stores = requireStores()
            val connection = pairedConnection(stores)
            val archived = nodeGateway.archiveProfile(connection, profileId, revision)
            stores.cache.upsertProfile(archived)
            archived
        }

    suspend fun fetchNodeSettings(): Result<NodeSettings> = runSuspending {
        nodeGateway.getNodeSettings(pairedConnection(requireStores()))
    }

    suspend fun saveNodeSettings(
        nodeName: String,
        publicOrigin: String,
        limits: NodeLimits,
        revision: Int,
    ): Result<NodeSettings> = runSuspending {
        val stores = requireStores()
        val saved = nodeGateway.updateNodeSettings(
            pairedConnection(stores),
            NodeSettingsWriteRequest(
                nodeName = nodeName.trim(),
                publicOrigin = publicOrigin.trim(),
                limits = limits,
                revision = revision,
            ),
        )
        val paired = stores.cache.getPaired()
        if (paired != null && paired.nodeName != saved.nodeName) {
            stores.cache.savePaired(paired.copy(nodeName = saved.nodeName))
        }
        saved
    }

    suspend fun fetchNodeProjects(): Result<List<ProjectDetail>> = runSuspending {
        nodeGateway.getProjectDetails(pairedConnection(requireStores()))
    }

    suspend fun saveNodeProject(
        projectId: String?,
        draft: ProjectWriteRequest,
    ): Result<ProjectDetail> = runSuspending {
        val connection = pairedConnection(requireStores())
        val clean = draft.copy(
            id = draft.id?.trim()?.takeIf { it.isNotEmpty() },
            name = draft.name.trim(),
            root = draft.root.trim(),
        )
        if (clean.name.isEmpty() || clean.root.isEmpty()) {
            throw ClientError("invalid_input", "Project name and root are required.")
        }
        if (clean.maxWorkers < 1) {
            throw ClientError("invalid_input", "Max workers must be at least 1.")
        }
        if (projectId == null) {
            if (clean.id.isNullOrEmpty()) {
                throw ClientError("invalid_input", "Project id is required.")
            }
            nodeGateway.createProject(connection, clean.copy(revision = null))
        } else {
            val revision = clean.revision
                ?: throw ClientError("invalid_input", "Project revision is missing.")
            nodeGateway.updateProject(connection, projectId, clean.copy(id = projectId, revision = revision))
        }
    }

    suspend fun deleteNodeProject(id: String, revision: Int): Result<Unit> = runSuspending {
        nodeGateway.deleteProject(pairedConnection(requireStores()), id, revision)
    }

    suspend fun fetchNodeModels(): Result<List<NodeModel>> = runSuspending {
        nodeGateway.getModelDetails(pairedConnection(requireStores()))
    }

    suspend fun saveNodeModel(
        alias: String?,
        draft: ModelWriteRequest,
    ): Result<NodeModel> = runSuspending {
        val connection = pairedConnection(requireStores())
        val clean = draft.copy(
            alias = draft.alias?.trim()?.takeIf { it.isNotEmpty() },
            name = draft.name.trim(),
            provider = draft.provider.trim(),
            modelId = draft.modelId.trim(),
            efforts = draft.efforts.map { it.trim() }.filter { it.isNotEmpty() },
            defaultEffort = draft.defaultEffort.trim(),
        )
        if (clean.name.isEmpty() || clean.provider.isEmpty() || clean.modelId.isEmpty()) {
            throw ClientError("invalid_input", "Model name, provider and model id are required.")
        }
        if (alias == null) {
            if (clean.alias.isNullOrEmpty()) {
                throw ClientError("invalid_input", "Model alias is required.")
            }
            nodeGateway.createModel(connection, clean.copy(revision = null))
        } else {
            val revision = clean.revision
                ?: throw ClientError("invalid_input", "Model revision is missing.")
            nodeGateway.updateModel(connection, alias, clean.copy(alias = alias, revision = revision))
        }
    }

    suspend fun deleteNodeModel(alias: String, revision: Int): Result<Unit> = runSuspending {
        nodeGateway.deleteModel(pairedConnection(requireStores()), alias, revision)
    }

    suspend fun fetchNodeProviders(): Result<List<NodeProvider>> = runSuspending {
        nodeGateway.getProviders(pairedConnection(requireStores()))
    }

    suspend fun setNodeProviderKey(providerId: String, rawKey: String): Result<NodeProvider> =
        runSuspending {
            val clean = rawKey.trim()
            if (clean.isEmpty()) {
                throw ClientError("invalid_input", "Enter an API key.")
            }
            nodeGateway.setProviderKey(pairedConnection(requireStores()), providerId, clean)
        }

    suspend fun clearNodeProviderKey(providerId: String): Result<NodeProvider> = runSuspending {
        nodeGateway.clearProviderKey(pairedConnection(requireStores()), providerId)
    }

    suspend fun fetchNodeDevices(): Result<List<NodeDevice>> = runSuspending {
        nodeGateway.getDevices(pairedConnection(requireStores()))
    }

    suspend fun fetchNodeLogs(limit: Int = 200): Result<List<NodeLogEntry>> = runSuspending {
        nodeGateway.getLogs(pairedConnection(requireStores()), limit)
    }

    suspend fun addTodo(text: String): Result<Unit> = runSuspending {
        requireStores().todos.add(text)
    }

    suspend fun updateTodo(id: String, text: String? = null, done: Boolean? = null): Result<Unit> =
        runSuspending {
            requireStores().todos.update(id, text, done)
                ?: throw ClientError("not_found", "To-do item not found.")
            Unit
        }

    suspend fun deleteTodo(id: String): Result<Unit> = runSuspending {
        if (!requireStores().todos.delete(id)) {
            throw ClientError("not_found", "To-do item not found.")
        }
    }

    private fun requireStores(): AppStores =
        stores ?: throw ClientError("not_ready", "Local collab data is not ready.")

    private suspend fun pairedConnection(stores: AppStores): NodeConnection {
        val paired = stores.cache.getPaired()
            ?: throw ClientError("not_paired", "No Agent Node is paired.")
        return NodeConnection(
            origin = paired.origin,
            nodeName = paired.nodeName,
            deviceId = paired.deviceId,
            token = paired.token,
        )
    }

    @SuppressLint("HardwareIds")
    private fun deviceName(): String {
        val manufacturer = Build.MANUFACTURER?.trim().orEmpty()
        val model = Build.MODEL?.trim().orEmpty()
        val combined = listOf(manufacturer, model)
            .filter { it.isNotEmpty() }
            .joinToString(" ")
        return combined.ifEmpty { "Android" }.take(100)
    }

    private suspend fun <T> runSuspending(block: suspend () -> T): Result<T> {
        return try {
            Result.success(block())
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Result.failure(e)
        }
    }

    companion object {
        private const val MAX_PROMPT_CHARS = 32_000
        private const val MAX_MESSAGE_CHARS = 8000
    }
}
