package app.collab.data

import app.collab.db.MemoryEntity
import java.security.MessageDigest
import kotlin.math.ln
import kotlin.math.max
import kotlin.math.pow

internal data class RankedMemory(val id: Long, val scoped: ScopedMemory)

/** Tokenization, FTS query construction, BTREE-free BM25 scoring and content fingerprinting. */
internal object MemoryScoring {
    private const val BM25_K1 = 1.2
    private const val BM25_B = 0.75
    private const val MAX_QUERY_TOKENS = 32
    private val SAFE_FTS_TERM = Regex("^[\\p{L}\\p{N}_]+$")

    fun searchTokens(segmenter: WordSegmenter, key: String, value: String, tags: List<String>): String =
        segmenter.tokenize("$key $value ${tags.joinToString(" ")}")
            .filter { it.isNotBlank() }
            .joinToString(" ")

    fun queryTokens(segmenter: WordSegmenter, query: String): List<String> =
        segmenter.tokenize(query).filter { it.isNotBlank() }.distinct()

    /** Quotes each token and adds FTS prefix `*`; raw user text is never injected into MATCH. */
    fun matchQuery(tokens: List<String>): String? {
        if (tokens.isEmpty()) return null
        return tokens.take(MAX_QUERY_TOKENS).joinToString(" OR ") { token ->
            if (SAFE_FTS_TERM.matches(token)) {
                "$token*"
            } else {
                // Non-word segmenter output is quoted; never inject raw punctuation/operators.
                "\"${token.replace("\"", "\"\"")}\""
            }
        }
    }

    fun fingerprint(key: String, value: String, tags: List<String>): String {
        val digest = MessageDigest.getInstance("SHA-256")
            .digest("$key\u0000$value\u0000${tags.joinToString("\u0000")}".toByteArray(Charsets.UTF_8))
        return digest.joinToString("") { "%02x".format(it) }
    }

    fun rank(
        rows: List<MemoryEntity>,
        projectId: String,
        queryTokens: List<String>,
        now: Long,
        recencyWindowDays: Int,
    ): List<RankedMemory> {
        if (rows.isEmpty()) return emptyList()
        val windowMs = recencyWindowDays * MemoryStore.DAY_MS
        fun recency(entity: MemoryEntity): Double {
            val reference = max(entity.updatedAt, entity.lastUsedAt)
            val ageDays = (now - reference).coerceAtLeast(0).toDouble() / MemoryStore.DAY_MS
            return 0.5.pow(ageDays / MemoryStore.HALF_LIFE_DAYS)
        }
        val candidates = rows.filter { entity ->
            val reference = max(entity.updatedAt, entity.lastUsedAt)
            reference <= 0 || now - reference <= windowMs
        }
        if (candidates.isEmpty()) return emptyList()
        if (queryTokens.isEmpty()) {
            return candidates.map { entity ->
                val boost = if (entity.scope.isNotEmpty()) MemoryStore.PROJECT_BOOST else 1.0
                val score = entity.importance.coerceIn(1, 5) * recency(entity) * boost
                RankedMemory(entity.id, ScopedMemory(entity.scope.ifEmpty { null }, entity.toEntry()))
                    .let { ranked -> scored(ranked, score) }
            }.sortedWith(rankedOrder()).map { it.ranked }
        }
        val tokenLists = candidates.associate { entity ->
            entity.id to entity.searchTokens.split(' ').filter { it.isNotBlank() }
        }
        val avgLen = tokenLists.values.sumOf { it.size }.toDouble() / candidates.size.toDouble()
        val n = candidates.size.toDouble()
        val documentFrequency = HashMap<String, Int>()
        for (queryToken in queryTokens) {
            documentFrequency[queryToken] = tokenLists.values.count { tokens ->
                tokens.any { it == queryToken || it.startsWith(queryToken) }
            }
        }
        val results = ArrayList<ScoredRanked>()
        for (entity in candidates) {
            val tokens = tokenLists.getValue(entity.id)
            val length = tokens.size.toDouble()
            var relevance = 0.0
            for (queryToken in queryTokens) {
                val tf = tokens.count { it == queryToken || it.startsWith(queryToken) }
                if (tf == 0) continue
                val df = (documentFrequency[queryToken] ?: 0).toDouble()
                val idf = ln(1.0 + (n - df + 0.5) / (df + 0.5))
                val norm = if (avgLen > 0.0) {
                    BM25_K1 * (1.0 - BM25_B + BM25_B * length / avgLen)
                } else {
                    BM25_K1
                }
                relevance += idf * (tf * (BM25_K1 + 1.0)) / (tf + norm)
            }
            if (relevance <= 0.0) continue
            val boost = if (entity.scope.isNotEmpty()) MemoryStore.PROJECT_BOOST else 1.0
            val score = relevance * entity.importance.coerceIn(1, 5) * recency(entity) * boost
            val ranked = RankedMemory(entity.id, ScopedMemory(entity.scope.ifEmpty { null }, entity.toEntry()))
            results += ScoredRanked(ranked, score)
        }
        return results.sortedWith(rankedOrder()).map { it.ranked }
    }

    private data class ScoredRanked(val ranked: RankedMemory, val score: Double)

    private fun scored(ranked: RankedMemory, score: Double): ScoredRanked = ScoredRanked(ranked, score)

    private fun rankedOrder(): Comparator<ScoredRanked> = compareByDescending<ScoredRanked> { it.score }
        .thenByDescending { it.ranked.scoped.entry.importance }
        .thenByDescending { it.ranked.scoped.entry.updatedAt }
        .thenBy { it.ranked.scoped.entry.key }
        .thenBy { it.ranked.scoped.projectId.orEmpty() }

}
