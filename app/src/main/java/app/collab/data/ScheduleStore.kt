package app.collab.data

import app.collab.net.NodeJson
import app.collab.schedule.ScheduleEntry
import app.collab.schedule.ScheduleEvaluator
import java.time.ZoneId
import java.util.UUID
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.builtins.ListSerializer

/**
 * Persisted scheduled prompts stored only as settings-KV JSON. Evaluation is a pure local-time
 * check; a periodic worker asks [due] and calls [app.collab.director.DirectorEngine.runScheduledPrompt].
 */
class ScheduleStore(
    private val settings: SettingsStore,
    private val clock: () -> Long = System::currentTimeMillis,
) {
    private val mutex = Mutex()

    fun observe(): Flow<List<ScheduleEntry>> = settings.observeSetting(KEY_SCHEDULES).map(::decode)

    suspend fun snapshot(): List<ScheduleEntry> = decode(settings.getSetting(KEY_SCHEDULES))

    suspend fun get(id: String): ScheduleEntry? = snapshot().firstOrNull { it.id == id }

    suspend fun due(
        now: Long = clock(),
        zone: ZoneId = ZoneId.systemDefault(),
    ): List<ScheduleEntry> = ScheduleEvaluator.due(snapshot(), now, zone)

    suspend fun add(entry: ScheduleEntry): ScheduleEntry = mutex.withLock {
        val normalized = validate(entry)
        val current = currentLocked()
        require(current.size < MAX_SCHEDULES) { "Too many scheduled tasks (max $MAX_SCHEDULES)." }
        val created = normalized.copy(
            id = normalized.id.ifBlank { UUID.randomUUID().toString() },
            createdAt = normalized.createdAt.takeIf { it > 0 } ?: clock(),
        )
        val withNext = created.copy(
            nextRunAt = ScheduleEvaluator.nextRun(created, clock()),
        )
        persistLocked(current + withNext)
        withNext
    }

    suspend fun cancel(id: String): Boolean = mutex.withLock {
        val current = currentLocked()
        val next = current.filterNot { it.id == id }
        if (next.size == current.size) return@withLock false
        persistLocked(next)
        true
    }

    suspend fun setEnabled(id: String, enabled: Boolean): ScheduleEntry? = mutex.withLock {
        val current = currentLocked()
        val existing = current.firstOrNull { it.id == id } ?: return@withLock null
        val updated = existing.copy(enabled = enabled)
        val next = updated.copy(
            nextRunAt = if (enabled) ScheduleEvaluator.nextRun(updated, clock()) else null,
        )
        persistLocked(current.map { if (it.id == id) next else it })
        next
    }

    /** Marks a run as started at [now]; lastRunAt prevents re-firing the same occurrence. */
    suspend fun markStarted(id: String, now: Long): ScheduleEntry? = mutex.withLock {
        val current = currentLocked()
        val existing = current.firstOrNull { it.id == id } ?: return@withLock null
        val started = existing.copy(
            lastRunAt = now,
            lastStatus = ScheduleEntry.STATUS_RUNNING,
        )
        val next = started.copy(
            nextRunAt = ScheduleEvaluator.nextRun(started, now),
        )
        persistLocked(current.map { if (it.id == id) next else it })
        next
    }

    suspend fun markStatus(id: String, status: String): ScheduleEntry? = mutex.withLock {
        val current = currentLocked()
        val existing = current.firstOrNull { it.id == id } ?: return@withLock null
        val updated = existing.copy(lastStatus = status)
        persistLocked(current.map { if (it.id == id) updated else it })
        updated
    }

    private suspend fun currentLocked(): List<ScheduleEntry> = decode(settings.getSetting(KEY_SCHEDULES))

    private suspend fun persistLocked(entries: List<ScheduleEntry>) {
        if (entries.isEmpty()) {
            settings.deleteSetting(KEY_SCHEDULES)
        } else {
            settings.putSetting(
                KEY_SCHEDULES,
                NodeJson.encodeToString(SERIALIZER, entries),
            )
        }
    }

    private fun validate(entry: ScheduleEntry): ScheduleEntry {
        val name = entry.name.trim()
        require(name.isNotEmpty() && name.length <= MAX_NAME_CHARS) {
            "Schedule name must be 1..$MAX_NAME_CHARS characters."
        }
        val prompt = entry.prompt.trim()
        require(prompt.isNotEmpty() && prompt.length <= MAX_PROMPT_CHARS) {
            "Schedule prompt must be 1..$MAX_PROMPT_CHARS characters."
        }
        val tier = entry.tier.trim().ifEmpty { "good" }
        require(tier in TIERS) { "Schedule tier must be small, good, or slow." }
        val projectId = entry.projectId?.trim()?.takeIf { it.isNotEmpty() }
        return when (entry.kind) {
            ScheduleEntry.KIND_INTERVAL -> {
                val every = entry.everyMinutes
                    ?: throw IllegalArgumentException("everyMinutes is required for interval schedules.")
                require(every in ScheduleEvaluator.MIN_INTERVAL_MINUTES..ScheduleEvaluator.MAX_INTERVAL_MINUTES) {
                    "everyMinutes must be ${ScheduleEvaluator.MIN_INTERVAL_MINUTES}.." +
                        "${ScheduleEvaluator.MAX_INTERVAL_MINUTES}."
                }
                entry.copy(
                    name = name,
                    prompt = prompt,
                    tier = tier,
                    projectId = projectId,
                    everyMinutes = every,
                    localTime = null,
                )
            }

            ScheduleEntry.KIND_DAILY -> {
                val time = ScheduleEvaluator.parseLocalTime(entry.localTime)
                    ?: throw IllegalArgumentException("localTime must be HH:MM for daily schedules.")
                entry.copy(
                    name = name,
                    prompt = prompt,
                    tier = tier,
                    projectId = projectId,
                    everyMinutes = null,
                    localTime = "%02d:%02d".format(time.hour, time.minute),
                )
            }

            else -> throw IllegalArgumentException("Schedule kind must be interval or daily.")
        }
    }

    private fun decode(raw: String?): List<ScheduleEntry> {
        if (raw.isNullOrBlank()) return emptyList()
        return runCatching { NodeJson.decodeFromString(SERIALIZER, raw) }.getOrDefault(emptyList())
    }

    companion object {
        const val KEY_SCHEDULES = "director_schedules_v1"
        const val MAX_SCHEDULES = 50
        const val MAX_NAME_CHARS = 100
        const val MAX_PROMPT_CHARS = 4000
        private val TIERS = setOf("small", "good", "slow")
        private val SERIALIZER = ListSerializer(ScheduleEntry.serializer())
    }
}
