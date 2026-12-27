package app.collab.director

import app.collab.data.ChatStore
import app.collab.data.NodeDataStore
import app.collab.data.WorkerSummaryStore
import app.collab.data.trackWorkerMutation
import app.collab.model.ACTIVE_WORKER_STATUSES
import app.collab.model.PairedNode
import app.collab.model.RemoteNodeCachePolicy
import app.collab.model.TERMINAL_WORKER_STATUSES
import app.collab.model.WorkerSummary
import app.collab.net.NodeConnection
import app.collab.net.NodeException
import app.collab.net.NodeGateway
import app.collab.net.NodeJson
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.encodeToJsonElement
import kotlinx.serialization.json.put

internal const val TASK_WAIT_POLL_INTERVAL_MS = 1_000L
internal const val TASK_WAIT_MAX_IN_FLIGHT_HTTP = 4

/**
 * Bounded call-local `task_wait`: resolves missing IDs via direct GET /v1/workers/{id}, then polls
 * only active requested IDs directly until terminal or timeout. It never depends on the
 * foreground sync loop, opens no stream, and never aborts or steers Workers.
 */
internal suspend fun executeTaskWaitTool(
    args: JsonObject,
    workers: WorkerSummaryStore,
    gateway: NodeGateway,
    cache: NodeDataStore,
    chat: ChatStore,
    openConnection: suspend () -> NodeConnection,
    pollIntervalMs: Long = TASK_WAIT_POLL_INTERVAL_MS,
): String {
    require(args.keys.all { it == "taskIds" || it == "timeoutSeconds" }) {
        "Unsupported task_wait argument."
    }
    val rawIds = args.requireStringArray("taskIds", TASK_WAIT_MAX_IDS)
    require(rawIds.isNotEmpty()) { "taskIds must contain at least one id." }
    val ids = LinkedHashSet<String>()
    for (raw in rawIds) {
        val id = raw.trim()
        require(id.isNotEmpty() && id.length <= 128) { "Invalid task id." }
        ids += id
    }
    val timeoutSeconds = args.optionalStrictInt("timeoutSeconds")
        ?: TASK_WAIT_DEFAULT_TIMEOUT_SECONDS
    require(timeoutSeconds in 1..TASK_WAIT_MAX_TIMEOUT_SECONDS) {
        "timeoutSeconds must be 1..$TASK_WAIT_MAX_TIMEOUT_SECONDS."
    }
    val ordered = ids.toList()
    val summaries = LinkedHashMap<String, WorkerSummary>()
    for (id in ordered) {
        workers.get(id)?.let { summaries[id] = it }
    }
    val missing = ordered.filter { it !in summaries }
    val hasActive = summaries.values.any { it.status !in TERMINAL_WORKER_STATUSES }
    val nodeConnection = if (missing.isNotEmpty() || hasActive) openConnection() else null
    if (nodeConnection != null) ensureStillOwned(cache, nodeConnection)

    val trackedActive = HashSet<String>()
    val httpSlots = Semaphore(TASK_WAIT_MAX_IN_FLIGHT_HTTP)
    if (nodeConnection != null && missing.isNotEmpty()) {
        val fetched = coroutineScope {
            missing.map { id ->
                async { id to fetchRequestedWorker(gateway, nodeConnection, id, httpSlots) }
            }.awaitAll()
        }
        ensureStillOwned(cache, nodeConnection)
        for ((id, worker) in fetched) {
            summaries[id] = applyDirectWorker(worker, nodeConnection, workers, cache, chat, trackedActive)
        }
    }

    if (nodeConnection != null && ordered.any { summaries.getValue(it).status !in TERMINAL_WORKER_STATUSES }) {
        withTimeoutOrNull(timeoutSeconds * 1000L) {
            while (true) {
                val activeIds = ordered.filter {
                    summaries.getValue(it).status !in TERMINAL_WORKER_STATUSES
                }
                if (activeIds.isEmpty()) return@withTimeoutOrNull
                delay(pollIntervalMs)
                ensureStillOwned(cache, nodeConnection)
                val results = coroutineScope {
                    activeIds.map { id ->
                        async { id to fetchForPoll(gateway, nodeConnection, id, httpSlots) }
                    }.awaitAll()
                }
                ensureStillOwned(cache, nodeConnection)
                for ((id, result) in results) {
                    result.getOrNull()?.let { worker ->
                        summaries[id] = applyDirectWorker(
                            worker,
                            nodeConnection,
                            workers,
                            cache,
                            chat,
                            trackedActive,
                        )
                    }
                }
            }
        }
        ensureStillOwned(cache, nodeConnection)
    }
    return taskWaitJson(ordered.map { summaries.getValue(it) })
}

private suspend fun fetchRequestedWorker(
    gateway: NodeGateway,
    connection: NodeConnection,
    id: String,
    httpSlots: Semaphore,
): WorkerSummary = httpSlots.withPermit {
    try {
        gateway.getWorker(connection, id)
    } catch (e: NodeException) {
        if (e.status == 404) {
            throw NodeException(404, "unknown_task", "Unknown task id: $id")
        }
        throw e
    }
}

private suspend fun fetchForPoll(
    gateway: NodeGateway,
    connection: NodeConnection,
    id: String,
    httpSlots: Semaphore,
): Result<WorkerSummary> = try {
    Result.success(fetchRequestedWorker(gateway, connection, id, httpSlots))
} catch (e: CancellationException) {
    throw e
} catch (e: NodeException) {
    if (e.status == 404) throw e
    Result.failure(e)
} catch (e: Exception) {
    Result.failure(e)
}

private suspend fun applyDirectWorker(
    worker: WorkerSummary,
    connection: NodeConnection,
    workers: WorkerSummaryStore,
    cache: NodeDataStore,
    chat: ChatStore,
    trackedActive: MutableSet<String>,
): WorkerSummary {
    val owner = ownedPaired(cache, connection)
    val existing = workers.get(worker.id)
    val current = if (existing == null) {
        workers.mergeMutation(worker)
    } else {
        workers.mergeObserved(worker)
    }
    if (current.status in ACTIVE_WORKER_STATUSES && trackedActive.add(current.id)) {
        cache.trackWorkerMutation(owner, current)
    }
    chat.upsertWorkerCard(current)
    return current
}

private suspend fun ensureStillOwned(cache: NodeDataStore, connection: NodeConnection) {
    ownedPaired(cache, connection)
}

private suspend fun ownedPaired(cache: NodeDataStore, connection: NodeConnection): PairedNode {
    val paired = cache.getPaired()
    if (!RemoteNodeCachePolicy.ownsCache(paired, connection.nodeId, connection.deviceId)) {
        throw NodeException(0, "pairing_changed", "Agent Node pairing changed during task_wait.")
    }
    return paired!!
}

private fun taskWaitJson(summaries: List<WorkerSummary>): String = buildJsonObject {
    put("timedOut", summaries.any { it.status !in TERMINAL_WORKER_STATUSES })
    put(
        "tasks",
        buildJsonArray {
            for (summary in summaries) {
                val fields = NodeJson.encodeToJsonElement(WorkerSummary.serializer(), summary) as JsonObject
                add(
                    buildJsonObject {
                        fields.forEach { (key, value) -> put(key, value) }
                        put("timedOut", summary.status !in TERMINAL_WORKER_STATUSES)
                    },
                )
            }
        },
    )
}.toString()
