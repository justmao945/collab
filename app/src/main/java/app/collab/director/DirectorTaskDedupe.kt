package app.collab.director

import app.collab.model.ACTIVE_WORKER_STATUSES

/**
 * Deduplicates identical active task briefs created by this chat session. Task and schedule
 * creation act immediately; only duplicate-brief suppression remains.
 */
internal class DirectorTaskDedupe {
    private val lock = Any()
    private val briefWorkers = HashMap<String, String>()

    /** Returns an existing active worker id for the identical project+tier+brief, else null. */
    fun activeDuplicate(
        projectId: String,
        tier: String,
        brief: String,
        statusOf: (String) -> String?,
    ): String? {
        val key = briefKey(projectId, tier, brief)
        val id = synchronized(lock) { briefWorkers[key] } ?: return null
        val status = statusOf(id)
        if (status != null && status in ACTIVE_WORKER_STATUSES) return id
        synchronized(lock) { if (briefWorkers[key] == id) briefWorkers.remove(key) }
        return null
    }

    fun rememberWorker(projectId: String, tier: String, brief: String, workerId: String) {
        if (workerId.isBlank()) return
        synchronized(lock) {
            briefWorkers[briefKey(projectId, tier, brief)] = workerId
        }
    }

    private fun briefKey(projectId: String, tier: String, brief: String): String =
        "$projectId|$tier|${brief.trim()}"
}
