package app.collab.data

import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/**
 * Phone-local delegation briefs keyed by worker id, stored in settings-KV JSON under
 * [KEY]. Only the Director's `task start` path writes here after a worker id is known; briefs
 * never come from the Node result API and are never logged. Newest [MAX_ENTRIES] are kept and
 * each brief is bounded to [MAX_BRIEF_CHARS].
 */
class WorkerBriefStore(private val settings: SettingsStore) {
    private val mutex = Mutex()

    suspend fun put(workerId: String, brief: String) {
        val key = workerId.trim()
        val text = brief.trim().take(MAX_BRIEF_CHARS)
        if (key.isEmpty() || text.isEmpty()) return
        mutex.withLock {
            val next = LinkedHashMap(decode(settings.getSetting(KEY)))
            next.remove(key)
            next[key] = text
            val trimmed = next.entries.toList().takeLast(MAX_ENTRIES).associateTo(LinkedHashMap()) {
                it.key to it.value
            }
            settings.putSetting(KEY, encode(trimmed))
        }
    }

    suspend fun get(workerId: String): String? = decode(settings.getSetting(KEY))[workerId.trim()]

    suspend fun remove(workerId: String) {
        val key = workerId.trim()
        if (key.isEmpty()) return
        mutex.withLock {
            val next = LinkedHashMap(decode(settings.getSetting(KEY)))
            if (next.remove(key) != null) settings.putSetting(KEY, encode(next))
        }
    }

    fun observe(): Flow<Map<String, String>> =
        settings.observeSetting(KEY).map(::decode)

    companion object {
        const val KEY = "worker_briefs_v1"
        const val MAX_BRIEF_CHARS = 8000
        const val MAX_ENTRIES = 50

        fun decode(raw: String?): Map<String, String> {
            if (raw == null) return emptyMap()
            val obj = Json.parseToJsonElement(raw) as? JsonObject
                ?: throw IllegalArgumentException("Worker briefs must be a JSON object.")
            val result = LinkedHashMap<String, String>()
            for ((key, value) in obj) {
                val brief = (value as? JsonPrimitive)?.takeIf { it.isString }?.content
                    ?: throw IllegalArgumentException("Worker brief '$key' must be a JSON string.")
                if (key.isBlank() || brief.isBlank()) {
                    throw IllegalArgumentException("Worker brief '$key' must be non-blank.")
                }
                result[key] = brief.take(MAX_BRIEF_CHARS)
            }
            return result.entries.toList().takeLast(MAX_ENTRIES).associateTo(LinkedHashMap()) {
                it.key to it.value
            }
        }

        fun encode(briefs: Map<String, String>): String = buildJsonObject {
            for ((workerId, brief) in briefs) put(workerId, brief)
        }.toString()
    }
}
