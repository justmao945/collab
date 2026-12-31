package app.collab.director

import app.collab.data.WorkerSummaryStore
import app.collab.model.ACTIVE_WORKER_STATUSES
import app.collab.model.ProjectSearchRequest
import app.collab.model.ProjectSearchResult
import app.collab.model.WorkerResult
import app.collab.model.WorkerSummary
import app.collab.net.NodeException
import app.collab.net.NodeGateway
import app.collab.net.NodeJson
import kotlinx.coroutines.CancellationException
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.encodeToJsonElement
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/** Read-only listing/search tools plus the terminal worker result digest for worker_done events. */
internal class DirectorSearchTools(
    private val nodes: DirectorNodeResolver,
    private val gateway: NodeGateway,
    private val workers: WorkerSummaryStore,
    private val json: Json,
) {
    suspend fun taskListTool(args: JsonObject): String {
        val projectId = args.optionalString("projectId")?.trim()?.takeIf { it.isNotEmpty() }
        val status = args.optionalString("status")?.trim()?.takeIf { it.isNotEmpty() }
        val limit = (args.optionalInt("limit") ?: DEFAULT_TASK_LIST_LIMIT).coerceIn(1, MAX_TASK_LIST_LIMIT)
        val activeOnly = status != null && status in ACTIVE_WORKER_STATUSES
        val paired = nodes.pairedNodes()
        val matched = ArrayList<WorkerSummary>()
        var truncated = false
        for (node in paired) {
            if (matched.size >= limit) {
                truncated = true
                break
            }
            nodes.routeOnNode(node.nodeId) { connection ->
                var cursor: String? = null
                var pages = 0
                var keepGoing = true
                while (keepGoing && pages < MAX_LIST_PAGES) {
                    val page = gateway.getWorkers(
                        connection = connection,
                        activeOnly = activeOnly,
                        after = cursor,
                        limit = MAX_PAGE_SIZE,
                    )
                    for (worker in page.workers) {
                        if (projectId != null && worker.projectId != projectId) continue
                        if (status != null && worker.status != status) continue
                        if (matched.size >= limit) {
                            truncated = true
                            keepGoing = false
                            break
                        }
                        matched += worker
                    }
                    pages++
                    cursor = page.nextCursor.takeIf { it.isNotBlank() }
                    if (cursor == null) keepGoing = false
                    if (cursor != null && pages >= MAX_LIST_PAGES) truncated = true
                    if (matched.size >= limit) {
                        if (cursor != null || keepGoing) truncated = true
                        keepGoing = false
                    }
                }
            }
        }
        return buildJsonObject {
            put(
                "workers",
                buildJsonArray {
                    for (worker in matched) {
                        add(json.encodeToJsonElement(WorkerSummary.serializer(), worker))
                    }
                },
            )
            put("count", matched.size)
            put("truncated", truncated)
        }.toString()
    }

    suspend fun projectGrepTool(args: JsonObject): String {
        val projectId = args.requireString("projectId").trim()
        val nodeId = args.optionalNodeId()
        val query = args.requireString("query").trim()
        require(query.length <= MAX_QUERY_CHARS) { "query is too long." }
        val glob = args.optionalString("glob")?.trim().orEmpty()
        require(glob.length <= MAX_QUERY_CHARS) { "glob is too long." }
        val maxResults = (args.optionalInt("maxResults") ?: DEFAULT_SEARCH_RESULTS)
            .coerceIn(1, MAX_SEARCH_RESULTS)
        val result = runSearch(
            projectId = projectId,
            nodeId = nodeId,
            request = ProjectSearchRequest(
                projectId = projectId,
                kind = KIND_GREP,
                query = query,
                glob = glob,
                maxResults = maxResults,
            ),
        )
        return encodeSearch(result)
    }

    suspend fun projectGlobTool(args: JsonObject): String {
        val projectId = args.requireString("projectId").trim()
        val nodeId = args.optionalNodeId()
        val pattern = args.requireString("pattern").trim()
        require(pattern.length <= MAX_QUERY_CHARS) { "pattern is too long." }
        val maxResults = (args.optionalInt("maxResults") ?: DEFAULT_SEARCH_RESULTS)
            .coerceIn(1, MAX_SEARCH_RESULTS)
        val result = runSearch(
            projectId = projectId,
            nodeId = nodeId,
            request = ProjectSearchRequest(
                projectId = projectId,
                kind = KIND_GLOB,
                query = pattern,
                glob = "",
                maxResults = maxResults,
            ),
        )
        return encodeSearch(result)
    }

    /**
     * Terminal worker_done message text. Adds the memory-only result digest when
     * `GET /v1/workers/{id}/result` is available; older Nodes (404) fall back to stats-only text.
     */
    fun workerDoneBaseMessage(workerId: String): String =
        "Worker completion event for $workerId. Its public WorkerSummary is available " +
            "only through task_status (status, stats and metrics); summarize visible status and " +
            "stats, continue or delegate follow-up work if needed, and never invent output content."

    /** Memory-only digest text for the worker_done wire message; null on older Nodes (404). */
    suspend fun workerDoneDigest(workerId: String): String? {
        val digest = fetchResultDigest(workerId) ?: return null
        return "Terminal result digest (from GET /v1/workers/$workerId/result; use only this " +
            "digest and the visible stats, never invent beyond them):\n$digest"
    }

    suspend fun workerDoneMessage(workerId: String): String {
        val base = workerDoneBaseMessage(workerId)
        val digest = workerDoneDigest(workerId) ?: return base
        return "$base\n\n$digest"
    }

    private suspend fun runSearch(
        projectId: String,
        nodeId: String?,
        request: ProjectSearchRequest,
    ): ProjectSearchResult {
        val node = nodes.resolveProjectNode(projectId, nodeId)
        val (result, _) = nodes.routeOnNode(node.nodeId) { connection ->
            gateway.searchProject(connection, request)
        }
        return result
    }

    private fun encodeSearch(result: ProjectSearchResult): String =
        NodeJson.encodeToString(ProjectSearchResult.serializer(), result)

    private suspend fun fetchResultDigest(workerId: String): String? {
        return try {
            val nodeId = workers.nodeIdFor(workerId)
                ?: nodes.resolveWorker(workerId, fetchOnKnownNode = false).nodeId
            val (result, _) = nodes.routeOnNode(nodeId) { connection ->
                gateway.getWorkerResult(connection, workerId)
            }
            val capped = result.copy(
                result = result.result.take(MAX_DIGEST_RESULT_CHARS),
                changedPaths = result.changedPaths.take(MAX_DIGEST_PATHS),
                testEvidence = result.testEvidence,
            )
            NodeJson.encodeToString(WorkerResult.serializer(), capped)
        } catch (e: CancellationException) {
            throw e
        } catch (e: NodeException) {
            null
        } catch (_: Exception) {
            null
        }
    }

    private fun JsonObject.optionalNodeId(): String? {
        val raw = optionalString("nodeId") ?: return null
        val id = raw.trim()
        require(id.isNotEmpty()) { "nodeId must not be blank." }
        require(id.length <= 64) { "nodeId is too long." }
        return id
    }

    companion object {
        const val MAX_TASK_LIST_LIMIT = 100
        const val DEFAULT_TASK_LIST_LIMIT = 20
        const val MAX_PAGE_SIZE = 200
        const val MAX_LIST_PAGES = 5
        const val MAX_QUERY_CHARS = 512
        const val DEFAULT_SEARCH_RESULTS = 50
        const val MAX_SEARCH_RESULTS = 200
        const val MAX_DIGEST_RESULT_CHARS = 8192
        const val MAX_DIGEST_PATHS = 64
        const val KIND_GREP = "grep"
        const val KIND_GLOB = "glob"
    }
}
