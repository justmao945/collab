package app.collab.data

/** Validation, prompt rendering and consolidation-plan policy for MemoryStore. */
internal object MemoryPolicy {
    private const val MAX_INJECTED_VALUE_CHARS = 300
    private const val MEMORY_HEADER = "## Memory"
    private val WHITESPACE = Regex("\\s+")
    private val SECRET_PATTERNS = listOf(
        Regex("(?i)\\b(?:bearer|basic)\\s+[A-Za-z0-9._~+/=-]{4,}"),
        Regex(
            "(?i)\\b(?:api[\\s_-]?key|apikey|token|secret|password|passwd|pwd|authorization|" +
                "private[\\s_-]?key)\\b\\s*[:=]\\s*\\S+",
        ),
        Regex("(?i)\\b(?:password|passwd|token|secret)\\s+is\\s+\\S+"),
        Regex("(?i)\\bprivate\\s+key\\b"),
        Regex("\\b(?:sk-[A-Za-z0-9_-]{8,}|sk-ant-[A-Za-z0-9_-]{8,}|ghp_[A-Za-z0-9]{8,}|xoxb-[A-Za-z0-9-]{8,})\\b"),
        Regex("-----BEGIN [A-Z ]*PRIVATE KEY-----"),
    )

    data class Validation(val entry: MemoryEntry? = null, val error: String? = null)

    fun normalizeKeyOrNull(raw: String): String? {
        if (hasBadControl(raw)) return null
        val key = normalizeText(raw).lowercase()
        if (key.isEmpty() || key.length > MemoryStore.MAX_KEY_CHARS) return null
        return key
    }

    fun normalizeText(raw: String): String = WHITESPACE.replace(raw.trim(), " ")

    private fun hasBadControl(raw: String): Boolean = raw.any { ch ->
        ch.isISOControl() && ch != '\n' && ch != '\r' && ch != '\t'
    }

    fun hasSecret(text: String): Boolean =
        SECRET_PATTERNS.any { pattern -> pattern.containsMatchIn(text) }

    fun validateCandidate(candidate: MemoryCandidate, scope: String?, now: Long): Validation {
        if (scope != null && (scope.length > MemoryStore.MAX_KEY_CHARS || hasBadControl(scope))) {
            return Validation(error = "Invalid project scope.")
        }
        val key = normalizeKeyOrNull(candidate.key)
            ?: return Validation(error = "Memory key must be 1..${MemoryStore.MAX_KEY_CHARS} characters.")
        val value = normalizeText(candidate.value)
        if (value.isEmpty()) return Validation(error = "Memory value must not be empty.")
        val kind = candidate.kind.trim().lowercase()
        if (kind !in MemoryKinds.ALL) {
            return Validation(error = "Memory kind must be one of ${MemoryKinds.ALL.joinToString(", ")}.")
        }
        if (candidate.importance !in 1..5) {
            return Validation(error = "Memory importance must be 1..5.")
        }
        if (!candidate.confidence.isFinite() || candidate.confidence !in 0.0..1.0) {
            return Validation(error = "Memory confidence must be 0..1.")
        }
        val source = when (candidate.source) {
            MemoryStore.SOURCE_MANUAL, MemoryStore.SOURCE_AUTO -> candidate.source
            else -> return Validation(error = "Unsupported memory source.")
        }
        val sourceWorkerId = candidate.sourceWorkerId.trim()
        if (sourceWorkerId.length > 128 || hasBadControl(sourceWorkerId)) {
            return Validation(error = "Invalid source worker id.")
        }
        val maxValue = if (source == MemoryStore.SOURCE_AUTO) {
            MemoryStore.MAX_AUTO_VALUE_CHARS
        } else {
            MemoryStore.MAX_VALUE_CHARS
        }
        if (value.length > maxValue) {
            return Validation(error = "Memory value must be 1..$maxValue characters.")
        }
        if (hasBadControl(candidate.key) || hasBadControl(candidate.value) ||
            hasSecret(key) || hasSecret(value)
        ) {
            return Validation(error = "Memory contains control characters or secret values.")
        }
        val tags = sanitizeTags(candidate.tags)
        if (tags.isFailure) return Validation(error = tags.exceptionOrNull()?.message.orEmpty())
        val cleanTags = tags.getOrDefault(emptyList())
        if (hasSecret(cleanTags.joinToString(" "))) {
            return Validation(error = "Memory tags contain secret values.")
        }
        if (source == MemoryStore.SOURCE_AUTO && candidate.importance < MemoryStore.AUTO_MIN_IMPORTANCE) {
            return Validation(
                error = "Automatic memory requires importance >= ${MemoryStore.AUTO_MIN_IMPORTANCE}.",
            )
        }
        return Validation(
            entry = MemoryEntry(
                key = key,
                value = value,
                updatedAt = now,
                kind = kind,
                importance = candidate.importance,
                confidence = candidate.confidence,
                source = source,
                sourceWorkerId = sourceWorkerId,
                tags = cleanTags,
                createdAt = now,
                lastUsedAt = 0,
                useCount = 0,
            ),
        )
    }

    fun sanitizeTags(raw: List<String>): Result<List<String>> {
        val cleaned = ArrayList<String>()
        for (tag in raw) {
            if (hasBadControl(tag)) return Result.failure(IllegalArgumentException("Invalid memory tag."))
            val value = normalizeText(tag).lowercase()
            if (value.isEmpty()) continue
            if (value.length > MemoryStore.MAX_TAG_CHARS) {
                return Result.failure(
                    IllegalArgumentException("Memory tag must be at most ${MemoryStore.MAX_TAG_CHARS} characters."),
                )
            }
            if (value !in cleaned) cleaned += value
        }
        if (cleaned.size > MemoryStore.MAX_TAGS) {
            return Result.failure(
                IllegalArgumentException("Memory supports at most ${MemoryStore.MAX_TAGS} tags."),
            )
        }
        return Result.success(cleaned)
    }

    fun render(ranked: List<ScopedMemory>, charLimit: Int): Pair<String, List<ScopedMemory>> {
        if (ranked.isEmpty()) return "" to emptyList()
        val lines = ArrayList<String>()
        val selected = ArrayList<ScopedMemory>()
        var used = MEMORY_HEADER.length
        for (scoped in ranked) {
            val prefix = if (scoped.projectId == null) "- " else "- [${scoped.projectId}] "
            val value = scoped.entry.value.take(MAX_INJECTED_VALUE_CHARS)
            val line = "$prefix${scoped.entry.key}: $value"
            if (used + 1 + line.length > charLimit) continue
            lines += line
            selected += scoped
            used += 1 + line.length
        }
        if (lines.isEmpty()) return "" to emptyList()
        return (listOf(MEMORY_HEADER) + lines).joinToString("\n") to selected
    }

    /** Applies one LLM consolidation plan atomically; returns null when anything is malformed. */
    fun applyPlan(data: MemoryData, plan: MemoryConsolidationPlan, now: Long): MemoryData? {
        val global = data.global.toMutableList()
        val projects = data.projects.mapValues { it.value.toMutableList() }.toMutableMap()
        fun allEntries(): Sequence<MemoryEntry> =
            global.asSequence() + projects.values.asSequence().flatten()
        val existingKeys = allEntries().map { it.key }.toSet()
        fun requireKey(raw: String): String? {
            val key = normalizeKeyOrNull(raw) ?: return null
            return key.takeIf { it in existingKeys }
        }
        val keepKeys = plan.keep.map { requireKey(it) ?: return null }
        val dropKeys = plan.drop.map { requireKey(it) ?: return null }.toSet()
        val updatePairs = plan.update.map { update ->
            val key = requireKey(update.key) ?: return null
            if (update.importance !in 1..5) return null
            key to update.importance
        }
        val merges = plan.merge.map { merge ->
            val into = requireKey(merge.into) ?: return null
            val from = merge.from.map { requireKey(it) ?: return null }
            if (into in from) return null
            val value = normalizeText(merge.value)
            if (value.isEmpty() || value.length > MemoryStore.MAX_VALUE_CHARS ||
                hasBadControl(merge.value) || hasSecret(value) || hasSecret(merge.into)
            ) {
                return null
            }
            Triple(into, from.toSet(), value)
        }
        // keepKeys are validated but entries not listed are retained unless dropped/merged away.
        if (keepKeys.isEmpty() && dropKeys.isEmpty() && updatePairs.isEmpty() && merges.isEmpty()) {
            return data.copy(
                global = global.toList(),
                projects = projects.mapValues { it.value.toList() }.filterValues { it.isNotEmpty() },
            )
        }
        fun MutableList<MemoryEntry>.mapEntries(transform: (MemoryEntry) -> MemoryEntry) {
            for (i in indices) this[i] = transform(this[i])
        }
        for ((key, importance) in updatePairs) {
            global.mapEntries { if (it.key == key) it.copy(importance = importance, updatedAt = now) else it }
            for (scope in projects.keys.toList()) {
                projects.getValue(scope).mapEntries { entry ->
                    if (entry.key == key) entry.copy(importance = importance, updatedAt = now) else entry
                }
            }
        }
        for ((into, from, value) in merges) {
            var targetFound = false
            global.mapEntries { entry ->
                if (entry.key == into) {
                    targetFound = true
                    entry.copy(value = value, updatedAt = now)
                } else {
                    entry
                }
            }
            for (scope in projects.keys.toList()) {
                projects.getValue(scope).mapEntries { entry ->
                    if (entry.key == into) {
                        targetFound = true
                        entry.copy(value = value, updatedAt = now)
                    } else {
                        entry
                    }
                }
            }
            if (!targetFound) return null
            global.removeAll { it.key in from }
            for (scope in projects.keys.toList()) {
                projects.getValue(scope).removeAll { it.key in from }
            }
        }
        if (dropKeys.isNotEmpty()) {
            global.removeAll { it.key in dropKeys }
            for (scope in projects.keys.toList()) {
                projects.getValue(scope).removeAll { it.key in dropKeys }
            }
        }
        val projectsSorted = projects.mapValues { it.value.toList() }.filterValues { it.isNotEmpty() }
        return data.copy(global = global.toList(), projects = projectsSorted)
    }
}
