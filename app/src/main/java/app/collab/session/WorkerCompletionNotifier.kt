package app.collab.session

import app.collab.data.SettingsStore
import app.collab.model.WorkerSummary
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.builtins.serializer
import kotlinx.serialization.json.Json

/** Persisted dedupe for completion notifications: each completion key is claimed at most once. */
interface NotificationDedupeStore {
    suspend fun claim(key: String): Boolean
}

/**
 * Posts one completion notification per worker execution/status identity. The dedupe key matches
 * the foreground completion trigger identity (worker id + turn + status), so a worker that
 * finishes is notified once across foreground polling, the grace window and periodic background
 * polling, including across process restarts.
 */
class WorkerCompletionNotifier(
    private val store: NotificationDedupeStore,
    private val post: (WorkerSummary) -> Unit,
) {
    suspend fun notifyCompleted(worker: WorkerSummary): Boolean {
        val key = completionKey(worker)
        if (key.isEmpty() || !store.claim(key)) return false
        runCatching { post(worker) }
        return true
    }

    companion object {
        const val KEY_NOTIFIED_WORKERS = "bg_notified_workers"

        fun completionKey(worker: WorkerSummary): String {
            val id = worker.id.trim()
            if (id.isEmpty()) return ""
            return "$id:${worker.turn}:${worker.status}"
        }
    }
}

/** Settings-KV JSON list (bounded) of already notified completion keys; never stores output. */
class SettingsNotificationDedupeStore(
    private val settings: SettingsStore,
) : NotificationDedupeStore {
    private val mutex = Mutex()

    override suspend fun claim(key: String): Boolean = mutex.withLock {
        val current = read()
        if (key in current) return@withLock false
        val next = (current + key).takeLast(MAX_KEYS)
        settings.putSetting(
            WorkerCompletionNotifier.KEY_NOTIFIED_WORKERS,
            json.encodeToString(serializer, next),
        )
        true
    }

    private suspend fun read(): List<String> {
        val raw = settings.getSetting(WorkerCompletionNotifier.KEY_NOTIFIED_WORKERS) ?: return emptyList()
        return runCatching { json.decodeFromString(serializer, raw) }.getOrDefault(emptyList())
    }

    companion object {
        private const val MAX_KEYS = 200
        private val json = Json { ignoreUnknownKeys = true }
        private val serializer = ListSerializer(String.serializer())
    }
}
