package app.collab

import android.app.Application
import android.net.Uri
import androidx.annotation.VisibleForTesting
import app.collab.data.ChatStore
import app.collab.data.ContextStore
import app.collab.data.DocumentStore
import app.collab.data.MemoryStore
import app.collab.data.NodeCacheStore
import app.collab.data.ScheduleStore
import app.collab.data.SettingsStore
import app.collab.data.TodoStore
import app.collab.data.WorkerSummaryStore
import app.collab.db.CollabDatabase
import app.collab.db.CollabDatabaseFactory
import app.collab.db.RoomTransactionRunner
import app.collab.director.DirectorEngine
import app.collab.director.DirectorTools
import app.collab.director.MemoryMaintenance
import app.collab.director.NodeSelectionConfirmationCoordinator
import app.collab.director.TaskCancelConfirmationCoordinator
import app.collab.model.AgentSettings
import app.collab.model.NodeEndpoint
import app.collab.model.WallpaperIds
import app.collab.resource.NodeResourceRepository
import app.collab.resource.resourceTransport
import app.collab.net.DirectorGateway
import app.collab.net.HttpDirectorGateway
import app.collab.net.ChannelNodeClient
import app.collab.net.NodeGateway
import app.collab.net.MultiNodeSyncController
import app.collab.net.NodeRouter
import app.collab.provider.ModelCatalog
import app.collab.provider.ProviderCatalog
import app.collab.provider.ProviderQuotaStore
import app.collab.provider.ProviderUsage
import app.collab.schedule.MemoryConsolidationAgent
import app.collab.schedule.ScheduledTaskAgent
import app.collab.schedule.ScheduledTaskRunner
import app.collab.schedule.ScheduledTaskRunnerImpl
import app.collab.session.BackgroundWork
import app.collab.session.DirectorForegroundService
import app.collab.session.NetworkChangeMonitor
import app.collab.storage.AndroidKeystoreCipher
import app.collab.storage.DbPassphraseStore
import app.collab.storage.SecretBox
import app.collab.storage.WallpaperImageStore
import java.io.File
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

class ClientError(val code: String, override val message: String) : Exception(message)

/**
 * Process-wide dependency container. The encrypted Room/SQLCipher database is opened lazily on a
 * background dispatcher. Any key/database failure fails closed (no plaintext fallback) and is
 * surfaced so the UI can offer an explicit native-data reset.
 */
class AppContainer(private val app: Application) {
    private val appJob = SupervisorJob()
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
    var sync: MultiNodeSyncController? = null
        private set

    @Volatile
    internal var nodeSession: AppNodeSession? = null

    @Volatile
    var resourceRepository: NodeResourceRepository? = null
        internal set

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
    val foreground: StateFlow<Boolean> = appForeground.asStateFlow()

    /** Updated by Activity lifecycle callbacks; used to avoid background FGS start attempts. */
    fun setAppForeground(value: Boolean) {
        appForeground.value = value
    }

    private val wallpaperImageStore = WallpaperImageStore(app)

    private val nodeRouter = NodeRouter()
    val nodeRoutes: StateFlow<Map<String, NodeEndpoint>> get() = nodeRouter.lastGoodEndpoints

    /** Wired by the schedule/Director side; null disables background schedule evaluation. */
    @Volatile
    var scheduledTaskRunner: ScheduledTaskRunner? = null
    private var networkMonitor: NetworkChangeMonitor? = null
    @VisibleForTesting
    var nodeGateway: NodeGateway = ChannelNodeClient.create()

    val providerQuotaStore = ProviderQuotaStore()

    @VisibleForTesting
    var directorGateway: DirectorGateway = HttpDirectorGateway.create(providerQuotaStore)

    /** Native app-level confirmation bridges for model-initiated cancel/node selection. */
    val taskCancelConfirmation = TaskCancelConfirmationCoordinator()
    val nodeSelectionConfirmation = NodeSelectionConfirmationCoordinator()

    @VisibleForTesting
    var clock: () -> Long = System::currentTimeMillis

    fun nowEpochSeconds(): Long = clock() / 1000L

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
            val memoryStore = MemoryStore(db.memoryDao(), settingsStore, clock)
            val scheduleStore = ScheduleStore(settingsStore, clock)
            scheduleStore.ensureBuiltin()
            scheduleStore.recoverInterruptedRuns()
            val chatStore = ChatStore(
                timelineDao = db.timelineDao(),
                pendingPromptDao = db.pendingPromptDao(),
                triggerDao = db.triggerDao(),
                transactions = tx,
                clock = clock,
            )
            val contextStore = ContextStore(db.contextDao(), tx, clock = clock)
            val todoStore = TodoStore(db.todoDao(), clock)
            val documentStore = DocumentStore(db.documentDao(), tx, clock)
            val cacheStore = NodeCacheStore(db, clock)
            // Legacy persisted remote Worker/Model/Sync rows belong to the removed event contract.
            cacheStore.clearLegacyRemoteCaches()
            val workerStore = WorkerSummaryStore()
            val consolidationAgent =
                MemoryConsolidationAgent(settingsStore, memoryStore, directorGateway, clock)
            val memoryMaintenance =
                MemoryMaintenance(settingsStore, memoryStore, directorGateway, clock, consolidationAgent)
            val tools = DirectorTools(
                todos = todoStore,
                settings = settingsStore,
                cache = cacheStore,
                workers = workerStore,
                gateway = nodeGateway,
                directorGateway = directorGateway,
                chat = chatStore,
                clock = clock,
                cancelConfirmation = taskCancelConfirmation,
                router = nodeRouter,
                nodeSelectionConfirmation = nodeSelectionConfirmation,
                memory = memoryStore,
                schedules = scheduleStore,
                memoryMaintenance = memoryMaintenance,
            )
            val scope = CoroutineScope(SupervisorJob(appJob) + Dispatchers.Default)
            sessionJob = scope.coroutineContext[Job]
            sessionScope = scope
            val directorEngine = DirectorEngine(
                scope = scope,
                chat = chatStore,
                contextStore = contextStore,
                settings = settingsStore,
                tools = tools,
                gateway = directorGateway,
                clock = clock,
                memoryMaintenance = memoryMaintenance,
            )
            val scheduledTaskAgent = ScheduledTaskAgent(
                settings = settingsStore,
                gateway = directorGateway,
                directorTools = tools,
                consolidationAgent = consolidationAgent,
                clock = clock,
            )
            val scheduleRunner = ScheduledTaskRunnerImpl(scheduleStore, scheduledTaskAgent, clock)
            val completionNotifier = BackgroundWork.notifier(app, settingsStore)
            val syncController = MultiNodeSyncController(
                scope = scope,
                cache = cacheStore,
                activityTracker = cacheStore,
                workers = workerStore,
                gateway = nodeGateway,
                foreground = appForeground,
                onWorkerTerminal = { _, worker ->
                    BackgroundWork.handleTerminal(directorEngine, completionNotifier, worker)
                },
                clock = clock,
                router = nodeRouter,
            )
            val appNodeSession = AppNodeSession(
                gateway = nodeGateway,
                cache = cacheStore,
                workers = workerStore,
                chat = chatStore,
                settings = settingsStore,
                sync = syncController,
                clock = clock,
                router = nodeRouter,
            )
            workerStore.requestCatchUpCallback = {
                scope.launch { syncController.refreshNow() }
            }
            database = db
            resourceRepository = NodeResourceRepository(
                app.cacheDir,
                resourceTransport(cacheStore, nodeRouter, nodeGateway),
                nodeGateway,
            ) { settingsStore.getResourceCacheLimitMb() * 1024L * 1024L }
            stores = AppStores(
                database = db,
                chat = chatStore,
                context = contextStore,
                todos = todoStore,
                documents = documentStore,
                settings = settingsStore,
                cache = cacheStore,
                tools = tools,
                workers = workerStore,
                memory = memoryStore,
                schedules = scheduleStore,
            )
            director = directorEngine
            scheduledTaskRunner = scheduleRunner
            sync = syncController
            nodeSession = appNodeSession
            ready = true

            // Foreground service while the Director runs or active workers may wake it. Android 12+
            // forbids background starts, so start only while an Activity is visible (or already running).
            scope.launch {
                combine(
                    directorEngine.state.map { it.active }.distinctUntilChanged(),
                    workerStore.activeCount.map { it > 0 }.distinctUntilChanged(),
                    appForeground,
                ) { directorActive, workersActive, foreground ->
                    Triple(directorActive, workersActive, foreground)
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
            syncController.start(cacheStore.observePairedNodes())
            directorEngine.startRecovery()
            networkMonitor?.stop()
            networkMonitor = NetworkChangeMonitor(app, nodeRouter) {
                syncController.refreshNow()
            }.also { it.start() }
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
        runCatching { networkMonitor?.stop() }
        networkMonitor = null
        runCatching { director?.stopConsumer() }
        runCatching { sync?.stop() }
        runCatching { taskCancelConfirmation.clear() }
        runCatching { nodeSelectionConfirmation.clear() }
        scheduledTaskRunner = null
        runCatching { providerQuotaStore.clear() }
        runCatching { sessionJob?.cancelAndJoin() }
        runCatching { stores?.workers?.clear() }
        sessionJob = null
        sessionScope = null
        runCatching { database?.close() }
        database = null
        stores = null
        resourceRepository = null
        director = null
        sync = null
        nodeSession = null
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
        node: NodeGateway = ChannelNodeClient.create(),
        gateway: DirectorGateway = HttpDirectorGateway.create(),
    ): Boolean = openMutex.withLock {
        closeLocked()
        deleteLocalFilesAndKeys()
        nodeRouter.resetAll()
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

            // A new user prompt supersedes every older queued/running prompt.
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
        requireStores().settings.saveApiKey(rawKey, ProviderCatalog.require(providerId).id)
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

    fun hasCustomWallpaper(): Boolean = wallpaperImageStore.hasImage()

    suspend fun selectWallpaper(id: String): Result<String> = runSuspending {
        val normalized = WallpaperIds.normalize(id)
        require(normalized != WallpaperIds.CUSTOM || wallpaperImageStore.hasImage()) {
            "No device wallpaper has been selected yet."
        }
        requireStores().settings.setWallpaper(normalized)
        normalized
    }

    suspend fun importCustomWallpaper(uri: Uri): Result<Unit> = runSuspending {
        val stores = requireStores()
        wallpaperImageStore.saveSelected(uri).getOrThrow()
        stores.settings.setWallpaper(WallpaperIds.CUSTOM)
    }

    internal fun requireNodeSession(): AppNodeSession =
        nodeSession ?: throw ClientError("not_ready", "Local collab data is not ready.")

    private fun requireStores(): AppStores =
        stores ?: throw ClientError("not_ready", "Local collab data is not ready.")

    internal suspend fun <T> runSuspending(block: suspend () -> T): Result<T> {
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
    }
}
