package app.collab.data

import app.collab.db.MemoryDao
import app.collab.db.MemoryEntity
import app.collab.net.NodeJson
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.builtins.serializer

/**
 * Phone-local Director memory backed by Room `memory` + external-content FTS table. Writes pass
 * the validation-only gate in [MemoryPolicy]; search uses the FTS MATCH index for the top 50
 * candidates, BM25-scored in Kotlin x importance x 30-day recency with top_k <= 8 and a hard
 * token budget. There is no entry-count cap. Consolidation plans are validated and applied
 * atomically through [MemoryDao.replaceAllForConsolidation].
 */
class MemoryStore(
    private val dao: MemoryDao,
    @Suppress("unused") private val settings: SettingsStore,
    private val clock: () -> Long = System::currentTimeMillis,
    private val segmenter: WordSegmenter = WordSegmenters.default(),
) {
    private val mutex = Mutex()

    fun observe(): Flow<MemoryData> = dao.observeAll().map(::toMemoryData)

    suspend fun snapshot(): MemoryData = toMemoryData(dao.getAll())

    suspend fun put(candidate: MemoryCandidate, projectId: String?): MemoryPutResult = mutex.withLock {
        val now = clock()
        val scope = normalizeScope(projectId)
        val scopeKey = scope ?: GLOBAL_SCOPE
        val validated = MemoryPolicy.validateCandidate(candidate, scope, now)
        val entry = validated.entry
        if (validated.error != null || entry == null) {
            return@withLock MemoryPutResult(MemoryPutStatus.REJECTED, null, validated.error.orEmpty())
        }
        val prior = dao.getByScopeKey(scopeKey, entry.key)
        val saved = if (prior != null) {
            val priorEntry = prior.toEntry()
            entry.copy(
                updatedAt = now,
                source = if (priorEntry.source == SOURCE_MANUAL || entry.source == SOURCE_MANUAL) {
                    SOURCE_MANUAL
                } else {
                    SOURCE_AUTO
                },
                sourceWorkerId = entry.sourceWorkerId.ifBlank { priorEntry.sourceWorkerId },
                createdAt = priorEntry.createdAt.takeIf { it > 0 } ?: now,
                lastUsedAt = priorEntry.lastUsedAt,
                useCount = priorEntry.useCount,
            )
        } else {
            entry
        }
        val entity = saved.toEntity(scopeKey, prior?.id ?: 0L)
        val id = dao.upsert(entity)
        val savedEntry = saved.copy(updatedAt = entity.updatedAt)
        MemoryPutResult(MemoryPutStatus.ACCEPTED, savedEntry, "").also { require(id > 0) }
    }

    suspend fun write(
        key: String,
        value: String,
        projectId: String?,
        kind: String = MemoryKinds.FACT,
        importance: Int = 3,
        confidence: Double = 0.8,
        tags: List<String> = emptyList(),
    ): MemoryEntry {
        val result = put(
            MemoryCandidate(
                key = key,
                value = value,
                kind = kind,
                importance = importance,
                confidence = confidence,
                source = SOURCE_MANUAL,
                tags = tags,
            ),
            projectId,
        )
        val entry = result.entry
        if (result.status == MemoryPutStatus.REJECTED || entry == null) {
            throw IllegalArgumentException(result.reason.ifBlank { "Invalid memory entry." })
        }
        return entry
    }

    suspend fun list(projectId: String?): List<ScopedMemory> {
        val scope = normalizeScope(projectId)
        val result = ArrayList<ScopedMemory>()
        for (entity in dao.getByScope(GLOBAL_SCOPE)) {
            result += ScopedMemory(null, entity.toEntry())
        }
        if (scope != null) {
            for (entity in dao.getByScope(scope)) {
                result += ScopedMemory(scope, entity.toEntry())
            }
        }
        return result
    }

    suspend fun forget(key: String, projectId: String?): Boolean = mutex.withLock {
        val cleanKey = MemoryPolicy.normalizeKeyOrNull(key) ?: return@withLock false
        val scopeKey = normalizeScope(projectId) ?: GLOBAL_SCOPE
        dao.deleteByScopeKey(scopeKey, cleanKey) > 0
    }

    /** Ranked, budget-capped FTS search with project boost and 30-day half-life recency. */
    suspend fun search(
        query: String,
        projectId: String? = null,
        topK: Int = MAX_TOP_K,
        maxTokens: Int = MAX_SEARCH_TOKENS,
        recencyWindowDays: Int = DEFAULT_RECENCY_DAYS,
    ): MemorySearchResult {
        require(topK in 1..MAX_TOP_K) { "top_k must be 1..$MAX_TOP_K." }
        require(maxTokens in MIN_SEARCH_TOKENS..MAX_SEARCH_TOKENS) {
            "max_tokens must be $MIN_SEARCH_TOKENS..$MAX_SEARCH_TOKENS."
        }
        require(recencyWindowDays in 1..MAX_RECENCY_DAYS) {
            "recency_window_days must be 1..$MAX_RECENCY_DAYS."
        }
        return mutex.withLock {
            val now = clock()
            val scopeKey = normalizeScope(projectId) ?: GLOBAL_SCOPE
            val ranked = rankedCandidates(query, scopeKey, now, recencyWindowDays)
                .take(topK)
            val rendered = MemoryPolicy.render(ranked.map { it.scoped }, maxTokens * 4)
            if (rendered.second.isEmpty()) return@withLock MemorySearchResult(emptyList(), 0)
            val idsByKey = ranked.associate { (it.scoped.projectId to it.scoped.entry.key) to it.id }
            val ids = rendered.second.mapNotNull { idsByKey[it.projectId to it.entry.key] }
            if (ids.isNotEmpty()) dao.touchUsed(ids, now)
            val refreshed = rendered.second.map { scoped ->
                scoped.copy(
                    entry = scoped.entry.copy(
                        useCount = scoped.entry.useCount + 1,
                        lastUsedAt = now,
                    ),
                )
            }
            val finalRender = MemoryPolicy.render(refreshed, maxTokens * 4)
            MemorySearchResult(finalRender.second, (finalRender.first.length + 3) / 4)
        }
    }

    /** Bounded `## Memory` section for the system prompt; latest user prompt is the query. */
    suspend fun injection(projectId: String?, query: String? = null): String {
        val scopeKey = normalizeScope(projectId) ?: GLOBAL_SCOPE
        val now = clock()
        val ranked = rankedCandidates(query.orEmpty(), scopeKey, now, DEFAULT_RECENCY_DAYS)
            .take(MAX_TOP_K)
        return MemoryPolicy.render(ranked.map { it.scoped }, MAX_INJECTION_CHARS).first
    }

    /** Atomically applies a validated LLM consolidation plan; malformed plans change nothing. */
    suspend fun applyConsolidation(plan: MemoryConsolidationPlan, now: Long): Boolean = mutex.withLock {
        val existing = dao.getAll()
        val current = toMemoryData(existing)
        val next = MemoryPolicy.applyPlan(current, plan, now) ?: return@withLock false
        val priorByIdentity = existing.associateBy { it.scope to it.key }
        val entities = ArrayList<MemoryEntity>()
        for (entry in next.global) entities += entry.toEntity(GLOBAL_SCOPE, priorByIdentity[GLOBAL_SCOPE to entry.key]?.id ?: 0L)
        for ((scope, entries) in next.projects) {
            for (entry in entries) entities += entry.toEntity(scope, priorByIdentity[scope to entry.key]?.id ?: 0L)
        }
        dao.replaceAllForConsolidation(entities)
        true
    }

    /** Validation-gated bulk ingest helper for candidates produced by maintenance. */
    suspend fun ingestCandidates(
        candidates: List<MemoryCandidate>,
        projectId: String? = null,
        workerId: String = "",
    ): List<MemoryPutResult> = candidates.map { candidate ->
        val withWorker = if (candidate.sourceWorkerId.isBlank()) {
            candidate.copy(sourceWorkerId = workerId)
        } else {
            candidate
        }
        put(withWorker, projectId)
    }

    private suspend fun rankedCandidates(
        query: String,
        scopeKey: String,
        now: Long,
        recencyWindowDays: Int,
    ): List<RankedMemory> {
        val queryTokens = if (query.isBlank()) emptyList() else MemoryScoring.queryTokens(segmenter, query)
        val rows = if (query.isBlank()) {
            dao.candidates(scopeKey, SEARCH_CANDIDATE_LIMIT)
        } else {
            val match = MemoryScoring.matchQuery(queryTokens) ?: return emptyList()
            dao.search(match, scopeKey, SEARCH_CANDIDATE_LIMIT)
        }
        return MemoryScoring.rank(rows, scopeKey, queryTokens, now, recencyWindowDays)
    }

    private fun toMemoryData(entities: List<MemoryEntity>): MemoryData {
        val global = ArrayList<MemoryEntry>()
        val projects = LinkedHashMap<String, MutableList<MemoryEntry>>()
        for (entity in entities.sortedWith(compareBy({ it.scope }, { it.updatedAt }, { it.key }))) {
            val entry = entity.toEntry()
            if (entity.scope == GLOBAL_SCOPE) {
                global += entry
            } else {
                projects.getOrPut(entity.scope) { ArrayList() } += entry
            }
        }
        return MemoryData(global = global, projects = projects)
    }

    private fun MemoryEntry.toEntity(scope: String, id: Long): MemoryEntity {
        val tagsJson = NodeJson.encodeToString(ListSerializer(String.serializer()), tags)
        return MemoryEntity(
            id = id,
            scope = scope,
            key = key,
            value = value,
            kind = kind,
            importance = importance,
            confidence = confidence,
            source = source,
            sourceWorkerId = sourceWorkerId,
            tags = tagsJson,
            createdAt = createdAt,
            updatedAt = updatedAt,
            lastUsedAt = lastUsedAt,
            useCount = useCount,
            fingerprint = MemoryScoring.fingerprint(key, value, tags),
            searchTokens = MemoryScoring.searchTokens(segmenter, key, value, tags),
        )
    }

    private fun normalizeScope(projectId: String?): String? =
        projectId?.trim()?.takeIf { it.isNotEmpty() }

    companion object {
        const val SOURCE_MANUAL = "manual"
        const val SOURCE_AUTO = "auto"
        const val MAX_KEY_CHARS = 128
        const val MAX_VALUE_CHARS = 1024
        const val MAX_AUTO_VALUE_CHARS = 300
        const val MAX_TAGS = 8
        const val MAX_TAG_CHARS = 32
        const val MAX_TOP_K = 8
        const val MIN_SEARCH_TOKENS = 100
        const val MAX_SEARCH_TOKENS = 600
        const val MAX_INJECTION_CHARS = 2400
        const val DEFAULT_RECENCY_DAYS = 30
        const val MAX_RECENCY_DAYS = 365
        const val AUTO_MIN_IMPORTANCE = 4
        const val HALF_LIFE_DAYS = 30.0
        const val PROJECT_BOOST = 1.5
        const val DAY_MS = 86_400_000L
        const val SEARCH_CANDIDATE_LIMIT = 50
        private const val GLOBAL_SCOPE = ""
    }
}
