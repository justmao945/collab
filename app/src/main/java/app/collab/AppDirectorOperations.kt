package app.collab

import app.collab.provider.ModelCatalog
import app.collab.provider.ProviderCatalog
import app.collab.provider.ProviderUsage
import app.collab.schedule.ScheduleEntry
import kotlinx.coroutines.CancellationException

/** Stop the active Director trigger; streamed text is kept in a stopped timeline row. */
suspend fun AppContainer.stopDirector(): Result<Unit> = runSuspending {
    val engine = director ?: throw ClientError("not_ready", "Director is not ready.")
    engine.interruptCurrent()
}

/** Re-enqueues an errored prompt without appending a duplicate user bubble. */
suspend fun AppContainer.retryPrompt(promptId: String): Result<Unit> = runSuspending {
    val stores = stores ?: throw ClientError("not_ready", "Local collab data is not ready.")
    val engine = director ?: throw ClientError("not_ready", "Director is not ready.")
    stores.chat.getPrompt(promptId) ?: throw ClientError("not_found", "Prompt was not found.")
    if (!stores.chat.requeuePrompt(promptId)) {
        throw ClientError("invalid_input", "This message is already running.")
    }
    engine.enqueuePrompt(promptId)
}

suspend fun AppContainer.deleteMemoryEntry(projectId: String?, key: String): Result<Boolean> =
    runSuspending {
        val stores = stores ?: throw ClientError("not_ready", "Local collab data is not ready.")
        stores.memory.forget(key, projectId)
    }

suspend fun AppContainer.setScheduleEnabled(id: String, enabled: Boolean): Result<Unit> =
    runSuspending {
        val stores = stores ?: throw ClientError("not_ready", "Local collab data is not ready.")
        stores.schedules.setEnabled(id, enabled)
            ?: throw ClientError("not_found", "Schedule was not found.")
    }

suspend fun AppContainer.deleteSchedule(id: String): Result<Unit> = runSuspending {
    val stores = stores ?: throw ClientError("not_ready", "Local collab data is not ready.")
    val existing = stores.schedules.get(id) ?: throw ClientError("not_found", "Schedule was not found.")
    if (existing.builtin) throw ClientError("invalid_input", "builtin schedule cannot be deleted")
    if (!stores.schedules.cancel(id)) throw ClientError("not_found", "Schedule was not found.")
}

suspend fun AppContainer.updateScheduleTime(id: String, localTime: String): Result<Unit> = runSuspending {
    val stores = stores ?: throw ClientError("not_ready", "Local collab data is not ready.")
    stores.schedules.update(id) { current -> current.copy(localTime = localTime.trim()) }
        ?: throw ClientError("not_found", "Schedule was not found.")
    Unit
}

suspend fun AppContainer.runScheduledPrompt(scheduleId: String): Result<Boolean> = runSuspending {
    val engine = director ?: throw ClientError("not_ready", "Director is not ready.")
    engine.runScheduledPrompt(scheduleId)
}

suspend fun AppContainer.dueSchedules(now: Long = clock()): List<ScheduleEntry> =
    stores?.schedules?.due(now).orEmpty()

suspend fun AppContainer.runDueSchedules(now: Long = clock()): Int {
    scheduledTaskRunner?.let { return it.runDueSchedules(now) }
    val engine = director ?: return 0
    if (engine.state.value.active) return 0
    var started = 0
    for (entry in dueSchedules(now)) {
        if (engine.runScheduledPrompt(entry.id)) started++
    }
    return started
}

suspend fun AppContainer.fetchProviderUsage(providerId: String): Result<ProviderUsage> =
    runSuspending {
        val provider = ProviderCatalog.require(providerId)
        val key = (stores ?: throw ClientError("not_ready", "Local collab data is not ready."))
            .settings.readApiKey(provider.id)?.trim().orEmpty()
        if (key.isEmpty()) throw ClientError("missing_api_key", "No API key saved.")
        directorGateway.providerUsage(provider.id, key)
    }

suspend fun AppContainer.testApiKey(
    providerId: String = ModelCatalog.DEFAULT_PROVIDER_ID,
    candidate: String?,
): Result<Unit> {
    val provider = ProviderCatalog.require(providerId)
    val key = candidate?.trim()?.takeIf { it.isNotEmpty() }
        ?: runCatching { stores?.settings?.readApiKey(provider.id) }.getOrNull()
        ?: return Result.failure(ClientError("missing_api_key", "No API key saved."))
    val sessionId = runCatching {
        stores?.settings?.getOrCreateSessionId()
    }.getOrNull() ?: "collab-key-test"
    return try {
        directorGateway.testApiKey(provider.id, key, sessionId)
        Result.success(Unit)
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        Result.failure(e)
    }
}
