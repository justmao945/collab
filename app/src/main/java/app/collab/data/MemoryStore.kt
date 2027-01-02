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
 * token budget. There is no entry-count cap. Consolidation mutates individual scopes atomically
 * through [mergeInScope] and [forgetInScope] without ever wiping the table.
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
                source = when {
                    priorEntry.source == SOURCE_MANUAL || entry.source == SOURCE_MANUAL -> SOURCE_MANUAL
                    priorEntry.source == SOURCE_ASSISTANT || entry.source == SOURCE_ASSISTANT -> SOURCE_ASSISTANT
                    else -> SOURCE_AUTO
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
        source: String = SOURCE_MANUAL,
    ): MemoryEntry {
        val result = put(
            MemoryCandidate(
                key = key,
                value = value,
                kind = kind,
                importance = importance,
                confidence = confidence,
                source = source,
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

    /** Reads one normalized key from exactly one scope, or null when absent. */
    suspend fun getInScope(projectId: String?, key: String): MemoryEntry? = mutex.withLock {
        val cleanKey = MemoryPolicy.normalizeKeyOrNull(key) ?: return@withLock null
        val scopeKey = normalizeScope(projectId) ?: GLOBAL_SCOPE
        dao.getByScopeKey(scopeKey, cleanKey)?.toEntry()
    }

    /** Non-empty scope counts keyed by "global" or projectId, in deterministic order. */
    suspend fun scopeCounts(): Map<String, Int> = mutex.withLock {
        val counts = LinkedHashMap<String, Int>()
        for (entity in dao.getAll()) {
            val name = if (entity.scope == GLOBAL_SCOPE) GLOBAL_SCOPE_NAME else entity.scope
            counts[name] = (counts[name] ?: 0) + 1
        }
        counts
    }

    /** Deterministic page inside exactly one scope: importance DESC, updatedAt DESC, key ASC. */
    suspend fun pageInScope(
        projectId: String?,
        offset: Int = 0,
        limit: Int = MAX_SCOPE_PAGE,
    ): List<MemoryEntry> = mutex.withLock {
        val scopeKey = normalizeScope(projectId) ?: GLOBAL_SCOPE
        dao.pageInScope(
            scopeKey,
            limit.coerceIn(1, MAX_SCOPE_PAGE),
            offset.coerceAtLeast(0),
        ).map { it.toEntry() }
    }

    /** Case-insensitive substring/token search restricted to a single scope (no cross-scope rows). */
    suspend fun searchInScope(
        projectId: String?,
        query: String,
        limit: Int = 20,
    ): List<MemoryEntry> = mutex.withLock {
        val scopeKey = normalizeScope(projectId) ?: GLOBAL_SCOPE
        val clean = MemoryPolicy.normalizeText(query).lowercase()
        if (clean.isEmpty()) return@withLock emptyList()
        val needles = LinkedHashSet<String>()
        needles += clean
        for (part in clean.split(' ')) if (part.isNotEmpty()) needles += part
        for (token in MemoryScoring.queryTokens(segmenter, query)) {
            val lowered = token.lowercase()
            if (lowered.isNotEmpty()) needles += lowered
        }
        dao.getByScope(scopeKey)
            .filter { entity ->
                val haystack = "${entity.key} ${entity.value}".lowercase()
                needles.any { haystack.contains(it) }
            }
            .sortedWith(
                compareByDescending<MemoryEntity> { it.importance }
                    .thenByDescending { it.updatedAt }
                    .thenBy { it.key },
            )
            .take(limit.coerceIn(1, MAX_SCOPE_PAGE))
            .map { it.toEntry() }
    }

    /**
     * Atomically merges existing [keys] in one scope into [into] with [value]. Every source key
     * must already exist in that exact scope; otherwise nothing changes and an error is returned.
     * Source metadata (earliest createdAt, highest importance, tags, use counters) is preserved.
     */
    suspend fun mergeInScope(
        projectId: String?,
        keys: List<String>,
        into: String,
        value: String,
        kind: String? = null,
        importance: Int? = null,
    ): MemoryMergeResult = mutex.withLock {
        val now = clock()
        val scope = normalizeScope(projectId)
        val scopeKey = scope ?: GLOBAL_SCOPE
        val intoKey = MemoryPolicy.normalizeKeyOrNull(into)
            ?: return@withLock MemoryMergeResult(false, "Invalid target key.")
        val sourceKeys = LinkedHashSet<String>()
        for (raw in keys) {
            val key = MemoryPolicy.normalizeKeyOrNull(raw)
                ?: return@withLock MemoryMergeResult(false, "Invalid source key.")
            sourceKeys += key
        }
        if (sourceKeys.isEmpty()) {
            return@withLock MemoryMergeResult(false, "At least one source key is required.")
        }
        if (importance != null && importance !in 1..5) {
            return@withLock MemoryMergeResult(false, "Memory importance must be 1..5.")
        }
        val sources = ArrayList<MemoryEntry>(sourceKeys.size)
        for (key in sourceKeys) {
            val entity = dao.getByScopeKey(scopeKey, key)
                ?: return@withLock MemoryMergeResult(false, "Memory key not found in scope: $key")
            sources += entity.toEntry()
        }
        val primary = sources.maxByOrNull { it.importance } ?: sources.first()
        val resolvedKind = kind?.trim()?.lowercase()?.takeIf { it.isNotEmpty() } ?: primary.kind
        val resolvedImportance = importance ?: sources.maxOf { it.importance }
        val tags = sources.asSequence().flatMap { it.tags.asSequence() }.distinct().take(MAX_TAGS).toList()
        val candidate = MemoryCandidate(
            key = intoKey,
            value = value,
            kind = resolvedKind,
            importance = resolvedImportance.coerceIn(1, 5),
            confidence = 0.95,
            source = SOURCE_MANUAL,
            sourceWorkerId = primary.sourceWorkerId,
            tags = tags,
        )
        val validated = MemoryPolicy.validateCandidate(candidate, scope, now)
        val validatedEntry = validated.entry
        if (validated.error != null || validatedEntry == null) {
            return@withLock MemoryMergeResult(
                false,
                validated.error ?: "Invalid merged memory entry.",
            )
        }
        val merged = validatedEntry.copy(
            updatedAt = now,
            createdAt = sources.minOf { it.createdAt },
            lastUsedAt = sources.maxOf { it.lastUsedAt },
            useCount = sources.maxOf { it.useCount },
        )
        val prior = dao.getByScopeKey(scopeKey, intoKey)
        dao.applyScopedMerge(merged.toEntity(scopeKey, prior?.id ?: 0L), scopeKey, sourceKeys.toList())
        MemoryMergeResult(
            success = true,
            mergedKey = intoKey,
            removedKeys = sourceKeys.filter { it != intoKey },
            sources = sourceKeys.size,
        )
    }

    /** Deletes [keys] only from one scope; returns the normalized keys actually removed. */
    suspend fun forgetInScope(projectId: String?, keys: List<String>): List<String> = mutex.withLock {
        val scopeKey = normalizeScope(projectId) ?: GLOBAL_SCOPE
        val deleted = ArrayList<String>()
        val seen = HashSet<String>()
        for (raw in keys) {
            val key = MemoryPolicy.normalizeKeyOrNull(raw) ?: continue
            if (!seen.add(key)) continue
            if (dao.deleteByScopeKey(scopeKey, key) > 0) deleted += key
        }
        deleted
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
        const val SOURCE_ASSISTANT = "assistant"
        const val SOURCE_AUTO = "auto"
        const val MAX_KEY_CHARS = 128
        const val MAX_VALUE_CHARS = 1024
        const val MAX_AUTO_VALUE_CHARS = 300
        const val MAX_TAGS = 8
        const val MAX_TAG_CHARS = 32
        const val MAX_TOP_K = 8
        const val MAX_SCOPE_PAGE = 50
        const val GLOBAL_SCOPE_NAME = "global"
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
