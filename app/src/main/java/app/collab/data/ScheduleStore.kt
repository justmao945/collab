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
 * Persisted scheduled tasks stored only as settings-KV JSON. Evaluation is a pure local-time
 * check; a periodic worker asks [due] and runs them to completion via the standalone schedule
 * runner, which records real status/report through [markStarted]/[markFinished].
 */
class ScheduleStore(
    private val settings: SettingsStore,
    private val clock: () -> Long = System::currentTimeMillis,
) {
    private val mutex = Mutex()

    fun observe(): Flow<List<ScheduleEntry>> =
        settings.observeSetting(KEY_SCHEDULES).map { raw -> withBuiltin(decode(raw)) }

    suspend fun snapshot(): List<ScheduleEntry> = mutex.withLock {
        ensureBuiltinLocked(currentLocked())
    }

    suspend fun get(id: String): ScheduleEntry? = snapshot().firstOrNull { it.id == id }

    suspend fun due(
        now: Long = clock(),
        zone: ZoneId = ZoneId.systemDefault(),
    ): List<ScheduleEntry> = ScheduleEvaluator.due(snapshot(), now, zone)

    /** Seeds the fixed built-in consolidation schedule once; existing user edits are preserved. */
    suspend fun ensureBuiltin(): ScheduleEntry = mutex.withLock {
        val current = ensureBuiltinLocked(currentLocked())
        current.first { it.id == BUILTIN_CONSOLIDATE_ID }
    }

    suspend fun add(entry: ScheduleEntry): ScheduleEntry = mutex.withLock {
        val current = ensureBuiltinLocked(currentLocked())
        val normalized = validate(entry.copy(builtin = false))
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
        val current = ensureBuiltinLocked(currentLocked())
        val existing = current.firstOrNull { it.id == id } ?: return@withLock false
        if (existing.builtin) return@withLock false
        persistLocked(current.filterNot { it.id == id })
        true
    }

    /** Applies a validated partial update atomically and recomputes nextRunAt. */
    suspend fun update(id: String, transform: (ScheduleEntry) -> ScheduleEntry): ScheduleEntry? = mutex.withLock {
        val current = ensureBuiltinLocked(currentLocked())
        val existing = current.firstOrNull { it.id == id } ?: return@withLock null
        val candidate = transform(existing)
        if (existing.builtin) {
            require(
                candidate.name == existing.name &&
                    candidate.prompt == existing.prompt &&
                    candidate.kind == existing.kind &&
                    candidate.everyMinutes == existing.everyMinutes &&
                    candidate.projectId == existing.projectId &&
                    candidate.tier == existing.tier,
            ) { "Builtin schedule only allows enabled and localTime updates." }
        }
        val validated = validate(candidate).copy(
            id = existing.id,
            builtin = existing.builtin,
            createdAt = existing.createdAt,
            lastRunAt = existing.lastRunAt,
            lastStatus = existing.lastStatus,
            lastReport = existing.lastReport,
        )
        val next = validated.copy(
            nextRunAt = if (validated.enabled) ScheduleEvaluator.nextRun(validated, clock()) else null,
        )
        persistLocked(current.map { if (it.id == id) next else it })
        next
    }

    suspend fun setEnabled(id: String, enabled: Boolean): ScheduleEntry? = mutex.withLock {
        val current = ensureBuiltinLocked(currentLocked())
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
        val current = ensureBuiltinLocked(currentLocked())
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

    /** Records the terminal status/report of a background run and schedules the next occurrence. */
    suspend fun markFinished(
        id: String,
        status: String,
        report: String? = null,
        now: Long = clock(),
    ): ScheduleEntry? = mutex.withLock {
        val current = ensureBuiltinLocked(currentLocked())
        val existing = current.firstOrNull { it.id == id } ?: return@withLock null
        val updated = existing.copy(
            lastStatus = status,
            lastReport = report?.trim()?.takeIf { it.isNotEmpty() }
                ?.take(ScheduleEntry.MAX_REPORT_CHARS),
            lastRunAt = now,
        )
        val next = updated.copy(
            nextRunAt = if (updated.enabled) ScheduleEvaluator.nextRun(updated, now) else null,
        )
        persistLocked(current.map { if (it.id == id) next else it })
        next
    }

    /** Converts any run left in [ScheduleEntry.STATUS_RUNNING] by a killed process into an error. */
    suspend fun recoverInterruptedRuns(now: Long = clock()): Int = mutex.withLock {
        val current = ensureBuiltinLocked(currentLocked())
        var recovered = 0
        val updated = current.map { entry ->
            if (entry.lastStatus != ScheduleEntry.STATUS_RUNNING) return@map entry
            recovered++
            val failed = entry.copy(
                lastStatus = ScheduleEntry.STATUS_ERROR,
                lastReport = INTERRUPTED_RUN_REPORT,
            )
            failed.copy(nextRunAt = if (failed.enabled) ScheduleEvaluator.nextRun(failed, now) else null)
        }
        if (recovered > 0) persistLocked(updated)
        recovered
    }

    suspend fun markStatus(id: String, status: String, report: String? = null): ScheduleEntry? =
        mutex.withLock {
            val current = ensureBuiltinLocked(currentLocked())
            val existing = current.firstOrNull { it.id == id } ?: return@withLock null
            val updated = existing.copy(
                lastStatus = status,
                lastReport = report?.trim()?.takeIf { it.isNotEmpty() }
                    ?.take(ScheduleEntry.MAX_REPORT_CHARS),
            )
            persistLocked(current.map { if (it.id == id) updated else it })
            updated
        }

    private suspend fun ensureBuiltinLocked(current: List<ScheduleEntry>): List<ScheduleEntry> {
        val existing = current.firstOrNull { it.id == BUILTIN_CONSOLIDATE_ID }
        if (existing == null) {
            val next = listOf(builtinEntry(clock())) + current
            persistLocked(next)
            return next
        }
        val time = ScheduleEvaluator.parseLocalTime(existing.localTime)
            ?: ScheduleEvaluator.parseLocalTime(BUILTIN_CONSOLIDATE_TIME)!!
        val localTime = "%02d:%02d".format(time.hour, time.minute)
        if (existing.builtin && existing.name == BUILTIN_CONSOLIDATE_NAME &&
            existing.prompt == BUILTIN_CONSOLIDATE_PROMPT && existing.kind == ScheduleEntry.KIND_DAILY &&
            existing.localTime == localTime && existing.everyMinutes == null
        ) {
            return current
        }
        val repaired = existing.copy(
            name = BUILTIN_CONSOLIDATE_NAME,
            prompt = BUILTIN_CONSOLIDATE_PROMPT,
            kind = ScheduleEntry.KIND_DAILY,
            everyMinutes = null,
            localTime = localTime,
            builtin = true,
        ).let { entry ->
            entry.copy(nextRunAt = if (entry.enabled) ScheduleEvaluator.nextRun(entry, clock()) else null)
        }
        val next = current.map { if (it.id == BUILTIN_CONSOLIDATE_ID) repaired else it }
        persistLocked(next)
        return next
    }

    private fun builtinEntry(now: Long): ScheduleEntry {
        val base = ScheduleEntry(
            id = BUILTIN_CONSOLIDATE_ID,
            name = BUILTIN_CONSOLIDATE_NAME,
            prompt = BUILTIN_CONSOLIDATE_PROMPT,
            kind = ScheduleEntry.KIND_DAILY,
            localTime = BUILTIN_CONSOLIDATE_TIME,
            enabled = true,
            builtin = true,
            createdAt = now,
        )
        return base.copy(nextRunAt = ScheduleEvaluator.nextRun(base, now))
    }

    private fun withBuiltin(entries: List<ScheduleEntry>): List<ScheduleEntry> =
        if (entries.any { it.id == BUILTIN_CONSOLIDATE_ID }) {
            entries
        } else {
            listOf(builtinEntry(clock())) + entries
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
        val report = entry.lastReport?.take(ScheduleEntry.MAX_REPORT_CHARS)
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
                    lastReport = report,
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
                    lastReport = report,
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
        const val BUILTIN_CONSOLIDATE_ID = "builtin-memory-consolidate"
        const val BUILTIN_CONSOLIDATE_NAME = "Consolidate memory"
        const val BUILTIN_CONSOLIDATE_TIME = "03:30"
        const val BUILTIN_CONSOLIDATE_PROMPT = "由定时任务智能体自动合并、归一并清理记忆。"
        const val INTERRUPTED_RUN_REPORT = "上次运行被中断（进程退出或重启）"
        const val MAX_SCHEDULES = 50
        const val MAX_NAME_CHARS = 100
        const val MAX_PROMPT_CHARS = 4000
        private val TIERS = setOf("small", "good", "slow")
        private val SERIALIZER = ListSerializer(ScheduleEntry.serializer())
    }
}
