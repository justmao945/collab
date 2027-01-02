package app.collab.director

import app.collab.data.ChatStore
import app.collab.data.NodeDataStore
import app.collab.data.SettingsStore
import app.collab.data.WorkerBriefStore
import app.collab.data.WorkerSummaryStore
import app.collab.data.trackWorkerMutation
import app.collab.model.ACTIVE_WORKER_STATUSES
import app.collab.model.ChildAgentExecutorIds
import app.collab.model.ChildAgentTier
import app.collab.model.ChildTierModelOverrides
import app.collab.model.agentFor
import app.collab.model.ModelToolCall
import app.collab.model.NodeConnection
import app.collab.model.PairedNode
import app.collab.model.ProjectInfo
import app.collab.model.ProjectReadRequest
import app.collab.model.WorkerCreateRequest
import app.collab.net.DirectorGateway
import app.collab.net.NodeException
import app.collab.net.NodeGateway
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/** Project, agent and worker orchestration tools; execution is sequential in model order. */
internal class DirectorNodeTools(
    private val settings: SettingsStore,
    private val cache: NodeDataStore,
    private val workers: WorkerSummaryStore,
    private val gateway: NodeGateway,
    private val chat: ChatStore,
    private val clock: () -> Long,
    private val cancelConfirmation: TaskCancelConfirmation,
    private val nodeSelectionConfirmation: NodeSelectionConfirmation,
    private val nodes: DirectorNodeResolver,
    private val dedupe: DirectorTaskDedupe,
    private val json: Json,
) {
    private val taskSteerMutex = Mutex()
    private val taskCancelMutex = Mutex()
    private val briefs = WorkerBriefStore(settings)

    suspend fun projectListTool(): String {
        val paired = nodes.pairedNodes()
        val projects = ArrayList<Pair<PairedNode, ProjectInfo>>()
        for (node in paired) {
            val (list, _) = nodes.routeOnNode(node.nodeId) { connection ->
                gateway.projectList(connection)
            }
            for (project in list) projects += node to project
        }
        return buildJsonObject {
            put(
                "projects",
                buildJsonArray {
                    for ((node, project) in projects) add(projectJson(node, project))
                },
            )
        }.toString()
    }

    suspend fun projectReadTool(args: JsonObject): String {
        val projectId = args.requireString("projectId")
        val nodeId = args.optionalNodeId()
        val path = args.optionalString("path") ?: ""
        require(!path.contains('\u0000')) { "Invalid path." }
        require(path.length <= 1024) { "Path is too long." }
        val offset = (args.optionalInt("offset") ?: 0).coerceAtLeast(0)
        val limit = (args.optionalInt("limit") ?: 200).coerceIn(1, 2000)
        val node = nodes.resolveProjectNode(projectId, nodeId)
        val request = ProjectReadRequest(
            projectId = projectId,
            nodeId = node.nodeId,
            path = path,
            offset = offset,
            limit = limit,
        )
        val (result, _) = nodes.routeOnNode(node.nodeId) {
            gateway.projectRead(it, request)
        }
        return result.toString()
    }

    suspend fun agentListTool(): String {
        val paired = nodes.pairedNodes()
        val executor = settings.getChildAgentExecutor()
        val overrides = if (executor == ChildAgentExecutorIds.BUILTIN) {
            settings.getBuiltinTierModelOverrides()
        } else {
            emptyMap()
        }
        val entries = ArrayList<JsonObject>()
        for (node in paired) {
            nodes.ensureCatalog(node)
            val catalogAgents = cache.catalog.agents(node.nodeId)
            for (tier in ChildAgentTier.ordered) {
                val agent = catalogAgents.agentFor(tier, executor)
                entries += tierAgentJson(
                    node = node,
                    tier = tier,
                    executor = executor,
                    profileId = agent?.id.orEmpty(),
                    agent = agent,
                    modelOverride = ChildTierModelOverrides.effectiveOverrideFor(tier.id, overrides),
                )
            }
        }
        return buildJsonObject {
            put("agents", buildJsonArray { entries.forEach(::add) })
        }.toString()
    }

    suspend fun taskStartTool(
        args: JsonObject,
        call: ModelToolCall,
        assistantLocalId: String,
    ): String {
        val projectId = args.requireString("projectId")
        val tierId = args.requireString("tier").trim()
        val tier = ChildAgentTier.fromId(tierId) ?: return toolError(
            "invalid_tier",
            "Unknown tier '$tierId'; use small, good, or slow.",
        )
        val executor = settings.getChildAgentExecutor()
        val tierOverride = if (executor == ChildAgentExecutorIds.BUILTIN) {
            settings.getBuiltinTierModelOverride(tier.id)
        } else {
            null
        }
        val nodeFilter = args.optionalNodeId()
        val name = args.optionalString("name")?.trim().orEmpty()
        if (name.isEmpty() || name.length > 80) {
            return toolError("invalid_name", "Task name is required (1..80 characters).")
        }
        val brief = args.requireString("brief").trim()
        require(brief.isNotEmpty() && brief.length <= 8000) { "Brief must be 1..8000 characters." }

        // Dedupe: an active worker with the same project+tier+brief created in this chat is reused.
        dedupe.activeDuplicate(projectId, tier.id, brief) { id -> workers.get(id)?.status }?.let { existingId ->
            workers.get(existingId)?.let { return workerJson(it, json) }
        }

        // Phone-local user-controlled cap on concurrent child tasks started by Director.
        val maxParallel = settings.getMaxParallelTasks()
        val activeCount = workers.snapshot().count { it.status in ACTIVE_WORKER_STATUSES }
        if (activeCount >= maxParallel) {
            return toolError(
                "max_parallel_reached",
                "Active child tasks ($activeCount) reached the max parallel limit ($maxParallel). " +
                    "Use task action=wait for running workers to finish, then start remaining todo items.",
            )
        }

        val candidates = nodes.resolveTaskCandidates(nodeFilter, projectId, tier, executor)
        val chosen = when {
            candidates.isEmpty() -> {
                val available = nodes.availableTaskCandidates(projectId, tier, executor)
                val combos = available.map(NodeTaskCandidate::toComboJson)
                return toolError(
                    "no_such_agent_or_project",
                    "No paired Agent Node has both tier '$tierId' ($executor) and project '$projectId'.",
                    candidates = combos,
                    available = combos,
                )
            }
            candidates.size == 1 -> candidates.single()
            else -> {
                val combos = candidates.map(NodeTaskCandidate::toComboJson)
                when (val decision = nodeSelectionConfirmation.request(candidates)) {
                    is NodeSelectionDecision.Selected -> candidates.firstOrNull {
                        it.nodeId == decision.nodeId
                    } ?: return toolError(
                        "node_unspecified",
                        "The selected Agent Node is no longer a candidate.",
                        candidates = combos,
                    )
                    NodeSelectionDecision.Dismissed -> return toolError(
                        "node_unspecified",
                        "Multiple Agent Nodes match this agent and project; the user dismissed the node picker.",
                        candidates = combos,
                    )
                }
            }
        }

        val profileId = chosen.profileId
        val key = "director:task:$assistantLocalId:${call.id}:${chosen.nodeId}:$projectId:$profileId"
        val requestId = cache.requestIdForKey(key, "worker_create")
        val (worker, connection) = nodes.routeOnNode(chosen.nodeId) { routed ->
            gateway.createWorker(
                connection = routed,
                request = WorkerCreateRequest(
                    requestId = requestId,
                    projectId = projectId,
                    profileId = profileId,
                    title = name,
                    brief = brief,
                    model = tierOverride?.modelId,
                    effort = tierOverride?.effort,
                ),
            )
        }
        val owner = nodes.ownedPaired(connection)
        val current = workers.mergeMutation(connection.nodeId, worker)
        cache.trackWorkerMutation(owner, current)
        chat.upsertWorkerCard(current)
        workers.requestCatchUpCallback?.invoke()
        briefs.put(current.id, brief)
        dedupe.rememberWorker(projectId, tier.id, brief, current.id)
        return workerJson(current, json)
    }

    suspend fun taskStatusTool(args: JsonObject): String {
        val workerId = args.requireString("workerId")
        val resolved = nodes.resolveWorker(workerId, fetchOnKnownNode = true)
        val worker = resolved.worker
            ?: throw NodeException(404, "unknown_task", "Unknown task id: $workerId")
        val connection = resolved.connection ?: nodes.openConnection(resolved.nodeId)
        val owner = nodes.ownedPaired(connection)
        val current = workers.mergeMutation(resolved.nodeId, worker)
        if (current.status in ACTIVE_WORKER_STATUSES) {
            cache.trackWorkerMutation(owner, current)
        }
        chat.upsertWorkerCard(current)
        return workerJson(current, json)
    }

    suspend fun taskWaitTool(args: JsonObject): String = executeTaskWaitTool(
        args = args,
        workers = workers,
        gateway = gateway,
        cache = cache,
        chat = chat,
        resolveWorker = { id, slots -> nodes.resolveWorker(id, fetchOnKnownNode = true, slots = slots) },
        openConnection = { nodeId -> nodes.openConnection(nodeId) },
    )

    suspend fun taskSteerTool(
        args: JsonObject,
        call: ModelToolCall,
        assistantLocalId: String,
    ): String = taskSteerMutex.withLock {
        val workerId = args.requireString("workerId")
        val message = args.requireString("message").trim()
        require(message.isNotEmpty() && message.length <= 8000) { "Message must be 1..8000 characters." }
        val resolved = nodes.resolveWorker(workerId, fetchOnKnownNode = false)
        val key = "director:steer:$assistantLocalId:${call.id}:$workerId"
        val requestId = cache.requestIdForKey(key, "worker_steer")
        val (worker, connection) = nodes.routeOnNode(
            resolved.nodeId,
            expectedDeviceId = resolved.connection?.deviceId,
        ) { routed ->
            gateway.steerWorker(routed, workerId, requestId, message)
        }
        val owner = nodes.ownedPaired(connection)
        val current = workers.mergeMutation(connection.nodeId, worker)
        cache.trackWorkerMutation(owner, current)
        chat.upsertWorkerCard(current)
        workers.requestCatchUpCallback?.invoke()
        return workerJson(current, json)
    }

    suspend fun taskCancelTool(
        args: JsonObject,
        call: ModelToolCall,
        assistantLocalId: String,
    ): String = taskCancelMutex.withLock {
        val workerId = args.requireString("workerId")
        val resolved = nodes.resolveWorker(workerId, fetchOnKnownNode = false)
        var connection: NodeConnection? = resolved.connection
        val target = resolved.worker
            ?: workers.get(workerId, resolved.nodeId)
            ?: run {
                val fetched = nodes.routeOnNode(resolved.nodeId) { gateway.getWorker(it, workerId) }
                connection = fetched.second
                fetched.first
            }
        if (connection == null) connection = nodes.openConnection(resolved.nodeId)
        val captured = requireNotNull(connection)
        nodes.ownedPaired(captured)
        val decision = cancelConfirmation.request(target)
        if (decision != TaskCancelDecision.CONFIRMED) {
            return toolError("user_declined", "User declined to cancel the worker.")
        }
        currentCoroutineContext().ensureActive()
        nodes.ownedPaired(captured)
        val key = "director:cancel:$assistantLocalId:${call.id}:$workerId"
        val requestId = cache.requestIdForKey(key, "worker_abort")
        val (worker, used) = nodes.routeOnNode(
            resolved.nodeId,
            expectedDeviceId = captured.deviceId,
        ) { routed ->
            gateway.abortWorker(routed, workerId, requestId)
        }
        val owner = nodes.ownedPaired(used)
        val current = workers.mergeMutation(used.nodeId, worker)
        cache.trackWorkerMutation(owner, current)
        chat.upsertWorkerCard(current)
        workers.requestCatchUpCallback?.invoke()
        return workerJson(current, json)
    }

    /** True when the default project exists on at least one paired node (or no project is set). */
    suspend fun projectAvailable(projectId: String?): Boolean {
        val target = projectId?.trim().orEmpty()
        if (target.isEmpty()) return true
        return try {
            val paired = nodes.pairedNodes()
            for (node in paired) {
                val found = try {
                    nodes.ensureCatalog(node)
                    cache.catalog.projects(node.nodeId).any { it.id == target }
                } catch (e: CancellationException) {
                    throw e
                } catch (_: Exception) {
                    false
                }
                if (found) return true
            }
            false
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            false
        }
    }

    private fun JsonObject.optionalNodeId(): String? {
        val raw = optionalString("nodeId") ?: return null
        val id = raw.trim()
        require(id.isNotEmpty()) { "nodeId must not be blank." }
        require(id.length <= 64) { "nodeId is too long." }
        return id
    }

    private fun toolError(
        code: String,
        message: String,
        candidates: List<JsonObject>? = null,
        available: List<JsonObject>? = null,
    ): String = toolErrorJson(code, message, candidates, available)
}
