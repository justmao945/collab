package app.collab.net

import app.collab.data.NodeCacheStore
import app.collab.data.SyncCursor
import app.collab.model.NodeEvent
import app.collab.model.NodeIdentity
import app.collab.model.PairedNode
import app.collab.model.RemoteNodeCachePolicy
import app.collab.model.WorkerSnapshot
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.json.JsonObject

/**
 * Keeps the encrypted Agent Node snapshots and event cursor up to date.
 *
 * Transport: plaintext WS /v1/ws?after=&epoch= on the trusted LAN when available, with
 * GET /v1/events fallback polling.
 * Snapshots replace caches; events are deduped by seq; epoch changes and gaps clear caches and
 * trigger a fresh snapshot. Terminal worker updates wake the serialized Director once.
 */
class NodeSyncController(
    private val scope: CoroutineScope,
    private val cache: NodeCacheStore,
    private val gateway: NodeGateway,
    private val onWorkerTerminal: suspend (WorkerSnapshot) -> Unit,
    private val clock: () -> Long = System::currentTimeMillis,
) {
    private val reducer = SyncReducer()
    private val mutex = Mutex()
    private val _status = MutableStateFlow(SyncStatus())
    val status: StateFlow<SyncStatus> = _status.asStateFlow()

    private var syncJob: Job? = null
    @Volatile
    private var currentSocket: EventSocketHandle? = null

    fun start(pairedFlow: Flow<PairedNode?>) {
        syncJob?.cancel()
        syncJob = scope.launch {
            pairedFlow.collectLatest { paired ->
                closeSocket()
                reducer.reset(SyncCacheState())
                if (paired == null) {
                    _status.value = SyncStatus()
                    return@collectLatest
                }
                runConnection(paired.toConnection())
            }
        }
    }

    fun stop() {
        syncJob?.cancel()
        syncJob = null
        closeSocket()
        _status.value = SyncStatus()
    }

    suspend fun refreshNow(): Result<Unit> {
        val paired = cache.getPaired() ?: return Result.failure(IllegalStateException("Not paired"))
        val result = runCatching {
            mutex.withLock { refreshAllLocked(paired.toConnection()) }
        }
        closeSocket()
        return result
    }

    /** Processes one raw WS/HTTP frame. Exposed for tests; the socket loop uses it too. */
    suspend fun handleFrame(text: String, connection: NodeConnection): Boolean {
        val obj = runCatching { SyncPayloadParser.json.parseToJsonElement(text) as? JsonObject }
            .getOrNull() ?: throw SyncFormatException("Sync frame is not a JSON object.")
        val parsed = SyncPayloadParser.parse(obj)
        return mutex.withLock { handleParsedLocked(parsed, connection) }
    }

    private suspend fun runConnection(connection: NodeConnection) = coroutineScope {
        var firstRefresh = true
        while (isActive) {
            if (firstRefresh) {
                firstRefresh = false
                runCatching { mutex.withLock { refreshAllLocked(connection) } }
                    .onFailure { error ->
                        _status.update {
                            it.copy(
                                syncing = false,
                                connected = false,
                                lastError = error.message ?: "Sync failed",
                            )
                        }
                    }
            }
            val opened = runWebSocket(connection)
            // Catch up or fall back to GET /v1/events polling.
            runCatching { mutex.withLock { pollEventsLocked(connection) } }
                .onFailure { error ->
                    _status.update {
                        it.copy(
                            connected = false,
                            usingWebSocket = false,
                            lastError = error.message ?: "Event poll failed",
                        )
                    }
                }
            delay(if (opened) WEBSOCKET_RECONNECT_DELAY_MS else FALLBACK_POLL_INTERVAL_MS)
        }
    }

    private suspend fun runWebSocket(connection: NodeConnection): Boolean = coroutineScope {
        val cursor = cache.getSyncCursor()
        val messages = Channel<String>(Channel.UNLIMITED)
        val closed = CompletableDeferred<Throwable?>()
        val opened = AtomicBoolean(false)
        var handle: EventSocketHandle? = null
        val listener = object : EventSocketListener {
            override fun onOpen() {
                opened.set(true)
                _status.update { it.copy(connected = true, usingWebSocket = true, lastError = null) }
            }

            override fun onMessage(text: String) {
                messages.trySend(text)
                _status.update { it.copy(connected = true) }
            }

            override fun onFailure(error: Throwable) {
                messages.close()
                closed.complete(error)
            }

            override fun onClosed() {
                messages.close()
                closed.complete(null)
            }
        }
        try {
            handle = gateway.openEventsSocket(connection, cursor.lastSeq, cursor.epoch, listener)
            currentSocket = handle
        } catch (e: Exception) {
            messages.close()
            closed.complete(e)
        }

        val consumer = launch {
            for (text in messages) {
                val closeRequested = runCatching { handleFrame(text, connection) }
                    .getOrElse { error ->
                        if (error is CancellationException) throw error
                        _status.update {
                            it.copy(lastError = error.message ?: "Sync frame failed")
                        }
                        false
                    }
                if (closeRequested) {
                    closeSocket()
                    closed.complete(null)
                    break
                }
            }
        }
        try {
            val error = closed.await()
            if (error != null) {
                _status.update {
                    it.copy(
                        usingWebSocket = false,
                        lastError = error.message ?: "WebSocket failed",
                    )
                }
            }
        } finally {
            messages.close()
            consumer.cancelAndJoin()
            currentSocket = null
            runCatching { handle?.close() }
            if (opened.get()) {
                _status.update { it.copy(usingWebSocket = false) }
            }
        }
        opened.get()
    }

    private suspend fun handleParsedLocked(
        parsed: ParsedSyncPayload,
        connection: NodeConnection,
    ): Boolean {
        if (!ownsCaches(connection)) return true
        return when (parsed) {
            is ParsedSyncPayload.Snapshot -> {
                applySnapshotLocked(parsed.snapshot, connection)
                false
            }

            is ParsedSyncPayload.Combined -> {
                applySnapshotLocked(parsed.snapshot, connection)
                applyEventsLocked(parsed.events, connection, allowResync = true)
            }

            is ParsedSyncPayload.Ready -> {
                if (parsed.reset) {
                    resetAndRefreshLocked(connection)
                    return true
                }
                val current = reducer.state
                when {
                    current.epoch == null -> {
                        refreshAllLocked(connection)
                        true
                    }

                    parsed.epoch != current.epoch -> {
                        resetAndRefreshLocked(connection)
                        true
                    }

                    parsed.headSeq > current.lastSeq -> {
                        pollEventsLocked(connection)
                    }

                    else -> false
                }
            }

            is ParsedSyncPayload.Events -> {
                if (parsed.reset) {
                    resetAndRefreshLocked(connection)
                    return true
                }
                val currentEpoch = reducer.state.epoch
                if (parsed.epoch != null && currentEpoch != null && parsed.epoch != currentEpoch) {
                    resetAndRefreshLocked(connection)
                    return true
                }
                applyEventsLocked(parsed.events, connection, allowResync = true)
            }
        }
    }

    private suspend fun applyEventsLocked(
        events: List<NodeEvent>,
        connection: NodeConnection,
        allowResync: Boolean,
    ): Boolean {
        if (!ownsCaches(connection)) return true
        val identity = identityOf(connection)
        for (event in events) {
            when (val result = reducer.applyEvent(event)) {
                is ApplySyncResult.EventApplied -> {
                    val worker = result.workerChanged
                    if (worker != null && !cache.upsertWorkerOwnedBy(identity, worker)) return true
                    val state = result.state
                    val cursor = SyncCursor(epoch = state.epoch, lastSeq = state.lastSeq, headSeq = state.headSeq)
                    if (!cache.saveSyncCursorOwnedBy(identity, cursor)) return true
                    if (result.needsRefresh) {
                        refreshCachedListsLocked(connection)
                    }
                    if (result.workerTerminal && worker != null) {
                        runCatching { onWorkerTerminal(worker) }
                    }
                    _status.update {
                        it.copy(connected = true, lastSyncedAt = clock(), lastError = null)
                    }
                }

                is ApplySyncResult.SnapshotApplied -> Unit
                ApplySyncResult.DuplicateIgnored -> Unit
                ApplySyncResult.GapNeedsSnapshot,
                ApplySyncResult.EpochChangedNeedsSnapshot,
                -> {
                    if (!allowResync) return true
                    resetAndRefreshLocked(connection)
                    return true
                }
            }
        }
        return false
    }

    private suspend fun applySnapshotLocked(snapshot: SyncSnapshot, connection: NodeConnection): Boolean {
        val cursor = SyncCursor(epoch = snapshot.epoch, lastSeq = snapshot.headSeq, headSeq = snapshot.headSeq)
        val stored = cache.replaceSnapshotOwnedBy(
            identityOf(connection), snapshot.projects.orEmpty(), snapshot.models.orEmpty(),
            snapshot.profiles.orEmpty(), snapshot.workers.orEmpty(), cursor,
        )
        if (!stored) return false
        reducer.applySnapshot(snapshot)
        _status.update {
            it.copy(
                syncing = false,
                connected = true,
                lastSyncedAt = clock(),
                lastError = null,
            )
        }
        return true
    }

    private suspend fun resetAndRefreshLocked(connection: NodeConnection) {
        if (!cache.clearNodeCachesOwnedBy(identityOf(connection))) return
        reducer.reset()
        refreshAllLocked(connection)
    }

    private suspend fun refreshAllLocked(connection: NodeConnection, retriesLeft: Int = 1) {
        _status.update { it.copy(syncing = true) }
        try {
            val payload = gateway.getEvents(connection, afterSeq = 0, epoch = null, limit = 200)
            when (val parsed = SyncPayloadParser.parse(payload)) {
                is ParsedSyncPayload.Snapshot -> {
                    applySnapshotLocked(parsed.snapshot, connection)
                }

                is ParsedSyncPayload.Combined -> {
                    applySnapshotLocked(parsed.snapshot, connection)
                    applyEventsLocked(parsed.events, connection, allowResync = false)
                    if (reducer.state.epoch != parsed.snapshot.epoch) {
                        if (retriesLeft > 0) refreshAllLocked(connection, retriesLeft - 1)
                    }
                }

                is ParsedSyncPayload.Events -> {
                    if (parsed.reset && retriesLeft > 0) {
                        if (!cache.clearNodeCachesOwnedBy(identityOf(connection))) return
                        reducer.reset()
                        refreshAllLocked(connection, retriesLeft - 1)
                        return
                    }
                    // Authoritative lists when no snapshot is bundled; cursor moves to headSeq.
                    val existing = cache.getSyncCursor()
                    fetchListsAndSetCursorLocked(
                        connection = connection,
                        epoch = parsed.epoch ?: existing.epoch ?: "",
                        headSeq = parsed.headSeq ?: existing.headSeq,
                    )
                }

                is ParsedSyncPayload.Ready -> {
                    val existing = cache.getSyncCursor()
                    fetchListsAndSetCursorLocked(
                        connection = connection,
                        epoch = parsed.epoch.ifBlank { existing.epoch ?: "" },
                        headSeq = parsed.headSeq,
                    )
                }
            }
            _status.update {
                it.copy(
                    syncing = false,
                    connected = true,
                    lastSyncedAt = clock(),
                    lastError = null,
                )
            }
        } catch (e: CancellationException) {
            _status.update { it.copy(syncing = false) }
            throw e
        } catch (e: Exception) {
            _status.update {
                it.copy(
                    syncing = false,
                    lastError = e.message ?: "Sync failed",
                )
            }
            throw e
        }
    }

    private suspend fun fetchListsAndSetCursorLocked(
        connection: NodeConnection,
        epoch: String,
        headSeq: Long,
    ) {
        val projects = gateway.getProjects(connection)
        val models = gateway.getModels(connection)
        val profiles = gateway.getProfiles(connection)
        val workers = gateway.getWorkers(connection)
        applySnapshotLocked(
            SyncSnapshot(epoch, headSeq, projects, models, profiles, workers), connection,
        )
    }

    private suspend fun refreshCachedListsLocked(connection: NodeConnection) {
        val cursor = cache.getSyncCursor()
        val projects = gateway.getProjects(connection)
        val models = gateway.getModels(connection)
        val profiles = gateway.getProfiles(connection)
        val workers = gateway.getWorkers(connection)
        val state = reducer.state.copy(
            projects = projects,
            models = models,
            profiles = profiles,
            // GET /v1/workers is authoritative immutable creation order; preserve it.
            workers = workers,
        )
        val syncCursor = SyncCursor(
            epoch = state.epoch ?: cursor.epoch,
            lastSeq = state.lastSeq.coerceAtLeast(cursor.lastSeq),
            headSeq = state.headSeq.coerceAtLeast(cursor.headSeq),
        )
        val stored = cache.replaceSnapshotOwnedBy(
            identityOf(connection), projects, models, profiles, state.workers, syncCursor,
        )
        if (stored) {
            reducer.reset(state)
        }
    }

    private suspend fun pollEventsLocked(connection: NodeConnection): Boolean {
        val cursor = cache.getSyncCursor()
        val payload = gateway.getEvents(
            connection = connection,
            afterSeq = cursor.lastSeq,
            epoch = cursor.epoch,
            limit = 200,
        )
        val parsed = SyncPayloadParser.parse(payload)
        return when (parsed) {
            is ParsedSyncPayload.Snapshot -> {
                applySnapshotLocked(parsed.snapshot, connection)
                false
            }

            is ParsedSyncPayload.Combined -> {
                applySnapshotLocked(parsed.snapshot, connection)
                applyEventsLocked(parsed.events, connection, allowResync = true)
            }

            is ParsedSyncPayload.Events -> {
                if (parsed.reset) {
                    resetAndRefreshLocked(connection)
                    return true
                }
                val currentEpoch = reducer.state.epoch
                if (parsed.epoch != null && currentEpoch != null && parsed.epoch != currentEpoch) {
                    resetAndRefreshLocked(connection)
                    return true
                }
                if (parsed.epoch != null && currentEpoch == null) {
                    // No local epoch yet: fetch an authoritative snapshot.
                    resetAndRefreshLocked(connection)
                    return true
                }
                if (parsed.events.isEmpty()) {
                    _status.update {
                        it.copy(connected = true, lastSyncedAt = clock(), lastError = null)
                    }
                    false
                } else {
                    applyEventsLocked(parsed.events, connection, allowResync = true)
                }
            }

            is ParsedSyncPayload.Ready -> false
        }
    }

    private suspend fun ownsCaches(connection: NodeConnection): Boolean =
        RemoteNodeCachePolicy.ownsCache(cache.getPaired(), connection.origin, connection.deviceId)

    private fun identityOf(connection: NodeConnection): NodeIdentity =
        NodeIdentity(origin = connection.origin, deviceId = connection.deviceId)

    private fun closeSocket() {
        val socket = currentSocket
        currentSocket = null
        if (socket != null) {
            runCatching { socket.close() }
        }
    }

    private fun PairedNode.toConnection() = NodeConnection(
        origin = origin,
        nodeName = nodeName,
        deviceId = deviceId,
        token = token,
    )

    companion object {
        private const val WEBSOCKET_RECONNECT_DELAY_MS = 1_000L
        private const val FALLBACK_POLL_INTERVAL_MS = 3_000L
    }
}
