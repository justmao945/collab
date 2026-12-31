package app.collab.data

import app.collab.net.NodeJson
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.Serializable

/** One phone-local memory entry scoped to the global scope or a project id. */
@Serializable
data class MemoryEntry(
    val key: String,
    val value: String,
    val updatedAt: Long = 0,
)

/** Settings-KV JSON shape for all Director memories. */
@Serializable
data class MemoryData(
    val global: List<MemoryEntry> = emptyList(),
    val projects: Map<String, List<MemoryEntry>> = emptyMap(),
)

/**
 * Phone-local Director memory persisted only as settings-KV JSON. Bounded to 200 entries per
 * scope, 1 KiB per value, and a 2 KiB injection section; oldest entries are dropped deterministically.
 */
class MemoryStore(
    private val settings: SettingsStore,
    private val clock: () -> Long = System::currentTimeMillis,
) {
    private val mutex = Mutex()

    fun observe(): Flow<MemoryData> = settings.observeSetting(KEY_MEMORY).map(::decode)

    suspend fun snapshot(): MemoryData = decode(settings.getSetting(KEY_MEMORY))

    suspend fun write(key: String, value: String, projectId: String?): MemoryEntry = mutex.withLock {
        val cleanKey = key.trim()
        require(cleanKey.isNotEmpty() && cleanKey.length <= MAX_KEY_CHARS) {
            "Memory key must be 1..$MAX_KEY_CHARS characters."
        }
        require(cleanKey.none { it.isISOControl() }) { "Memory key has control characters." }
        val cleanValue = value.trim()
        require(cleanValue.isNotEmpty() && cleanValue.length <= MAX_VALUE_CHARS) {
            "Memory value must be 1..$MAX_VALUE_CHARS characters."
        }
        val scope = normalizeScope(projectId)
        val entry = MemoryEntry(cleanKey, cleanValue, clock())
        val data = currentLocked()
        val next = if (scope == null) {
            data.copy(global = bounded(data.global.filterNot { it.key == cleanKey } + entry))
        } else {
            val existing = data.projects[scope].orEmpty()
            data.copy(
                projects = data.projects + (scope to bounded(existing.filterNot { it.key == cleanKey } + entry)),
            )
        }
        persistLocked(next)
        entry
    }

    suspend fun list(projectId: String?): List<ScopedMemory> {
        val scope = normalizeScope(projectId)
        val data = snapshot()
        val result = ArrayList<ScopedMemory>()
        for (entry in data.global.sortedBy { it.updatedAt }) {
            result += ScopedMemory(null, entry)
        }
        if (scope != null) {
            for (entry in data.projects[scope].orEmpty().sortedBy { it.updatedAt }) {
                result += ScopedMemory(scope, entry)
            }
        }
        return result
    }

    suspend fun forget(key: String, projectId: String?): Boolean = mutex.withLock {
        val cleanKey = key.trim()
        val scope = normalizeScope(projectId)
        val data = currentLocked()
        val next = if (scope == null) {
            val remaining = data.global.filterNot { it.key == cleanKey }
            if (remaining.size == data.global.size) return@withLock false
            data.copy(global = remaining)
        } else {
            val existing = data.projects[scope].orEmpty()
            val remaining = existing.filterNot { it.key == cleanKey }
            if (remaining.size == existing.size) return@withLock false
            val projects = if (remaining.isEmpty()) {
                data.projects - scope
            } else {
                data.projects + (scope to remaining)
            }
            data.copy(projects = projects)
        }
        persistLocked(next)
        true
    }

    /** Bounded `## Memory` section for the system context; oldest entries are dropped first. */
    suspend fun injection(projectId: String?): String {
        val scope = normalizeScope(projectId)
        val data = snapshot()
        val candidates = ArrayList<Pair<String?, MemoryEntry>>()
        for (entry in data.global) candidates += null to entry
        if (scope != null) {
            for (entry in data.projects[scope].orEmpty()) candidates += scope to entry
        }
        if (candidates.isEmpty()) return ""
        val ordered = candidates.sortedWith(
            compareByDescending<Pair<String?, MemoryEntry>> { it.second.updatedAt }
                .thenBy { it.second.key }
                .thenBy { it.first.orEmpty() },
        )
        val lines = ArrayList<String>()
        var used = MEMORY_HEADER.length
        for ((entryScope, entry) in ordered) {
            val prefix = if (entryScope == null) "- " else "- [$entryScope] "
            val value = entry.value.replace(WHITESPACE, " ").trim().take(MAX_INJECTED_VALUE_CHARS)
            val line = "$prefix${entry.key}: $value"
            if (used + 1 + line.length > MAX_INJECTION_CHARS) continue
            lines += line
            used += 1 + line.length
        }
        if (lines.isEmpty()) return ""
        return (listOf(MEMORY_HEADER) + lines).joinToString("\n")
    }

    private suspend fun currentLocked(): MemoryData = decode(settings.getSetting(KEY_MEMORY))

    private suspend fun persistLocked(data: MemoryData) {
        settings.putSetting(KEY_MEMORY, NodeJson.encodeToString(MemoryData.serializer(), data))
    }

    private fun bounded(entries: List<MemoryEntry>): List<MemoryEntry> {
        if (entries.size <= MAX_ENTRIES) return entries
        return entries.sortedBy { it.updatedAt }.takeLast(MAX_ENTRIES)
    }

    private fun decode(raw: String?): MemoryData {
        if (raw.isNullOrBlank()) return MemoryData()
        return runCatching { NodeJson.decodeFromString(MemoryData.serializer(), raw) }
            .getOrDefault(MemoryData())
    }

    private fun normalizeScope(projectId: String?): String? {
        val id = projectId?.trim().orEmpty()
        return id.takeIf { it.isNotEmpty() }
    }

    companion object {
        const val KEY_MEMORY = "director_memory_v1"
        const val MAX_ENTRIES = 200
        const val MAX_KEY_CHARS = 128
        const val MAX_VALUE_CHARS = 1024
        const val MAX_INJECTION_CHARS = 2048
        private const val MAX_INJECTED_VALUE_CHARS = 300
        private const val MEMORY_HEADER = "## Memory"
        private val WHITESPACE = Regex("\\s+")
    }
}

/** One memory entry with its optional project scope (null = global). */
data class ScopedMemory(
    val projectId: String?,
    val entry: MemoryEntry,
)
