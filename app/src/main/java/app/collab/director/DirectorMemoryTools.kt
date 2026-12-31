package app.collab.director

import app.collab.data.MemoryStore
import app.collab.data.ScheduleStore
import app.collab.schedule.ScheduleEntry
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/** Memory and scheduled-task tools; both persist only phone-local settings-KV JSON. */
internal class DirectorMemoryTools(
    private val memory: MemoryStore,
    private val schedules: ScheduleStore,
    private val gate: DirectorTaskGate,
) {
    suspend fun memoryWrite(args: JsonObject): String {
        val key = args.requireString("key")
        val value = args.requireString("value")
        val projectId = args.optionalString("projectId")?.trim()?.takeIf { it.isNotEmpty() }
        val entry = memory.write(key, value, projectId)
        return buildJsonObject {
            put(
                "memory",
                buildJsonObject {
                    put("key", entry.key)
                    put("value", entry.value)
                    put("updatedAt", entry.updatedAt)
                    if (projectId != null) put("projectId", projectId)
                },
            )
        }.toString()
    }

    suspend fun memoryList(args: JsonObject): String {
        val projectId = args.optionalString("projectId")?.trim()?.takeIf { it.isNotEmpty() }
        val entries = memory.list(projectId)
        return buildJsonObject {
            put(
                "memories",
                buildJsonArray {
                    for (scoped in entries) {
                        add(
                            buildJsonObject {
                                put("key", scoped.entry.key)
                                put("value", scoped.entry.value)
                                put("updatedAt", scoped.entry.updatedAt)
                                if (scoped.projectId != null) put("projectId", scoped.projectId)
                            },
                        )
                    }
                },
            )
        }.toString()
    }

    suspend fun memoryForget(args: JsonObject): String {
        val key = args.requireString("key")
        val projectId = args.optionalString("projectId")?.trim()?.takeIf { it.isNotEmpty() }
        if (!memory.forget(key, projectId)) {
            return toolErrorJson("not_found", "Memory entry not found.")
        }
        return buildJsonObject {
            put("deleted", true)
            put("key", key)
            if (projectId != null) put("projectId", projectId)
        }.toString()
    }

    suspend fun scheduleAdd(args: JsonObject): String {
        val name = args.requireString("name").trim()
        val prompt = args.requireString("prompt").trim()
        val kind = args.requireString("kind").trim()
        val everyMinutes = args.optionalInt("everyMinutes")
        val localTime = args.optionalString("localTime")
        val projectId = args.optionalString("projectId")?.trim()?.takeIf { it.isNotEmpty() }
        val tier = args.optionalString("tier")?.trim()?.takeIf { it.isNotEmpty() } ?: "good"
        val candidate = ScheduleEntry(
            name = name,
            prompt = prompt,
            kind = kind,
            everyMinutes = everyMinutes,
            localTime = localTime,
            projectId = projectId,
            tier = tier,
        )
        // Validate through the store's rules before asking the user.
        validateSchedule(candidate)
        val cadence = cadenceLabel(candidate)
        if (!gate.confirmSchedule(name, cadence, prompt)) {
            return toolErrorJson("declined_by_user", "The user declined to create this schedule.")
        }
        val created = schedules.add(candidate)
        return buildJsonObject { put("schedule", scheduleJson(created)) }.toString()
    }

    suspend fun scheduleList(): String {
        val entries = schedules.snapshot().sortedBy { it.createdAt }
        return buildJsonObject {
            put("schedules", buildJsonArray { entries.forEach { add(scheduleJson(it)) } })
        }.toString()
    }

    suspend fun scheduleCancel(args: JsonObject): String {
        val id = args.requireString("id").trim()
        if (!schedules.cancel(id)) {
            return toolErrorJson("not_found", "Schedule not found.")
        }
        return buildJsonObject {
            put("cancelled", true)
            put("id", id)
        }.toString()
    }

    private fun validateSchedule(entry: ScheduleEntry) {
        require(entry.name.isNotEmpty() && entry.name.length <= ScheduleStore.MAX_NAME_CHARS) {
            "Schedule name must be 1..${ScheduleStore.MAX_NAME_CHARS} characters."
        }
        require(entry.prompt.isNotEmpty() && entry.prompt.length <= ScheduleStore.MAX_PROMPT_CHARS) {
            "Schedule prompt must be 1..${ScheduleStore.MAX_PROMPT_CHARS} characters."
        }
        require(entry.tier in setOf("small", "good", "slow")) {
            "Schedule tier must be small, good, or slow."
        }
        when (entry.kind) {
            ScheduleEntry.KIND_INTERVAL -> {
                val every = entry.everyMinutes
                    ?: throw IllegalArgumentException("everyMinutes is required for interval schedules.")
                require(every >= app.collab.schedule.ScheduleEvaluator.MIN_INTERVAL_MINUTES &&
                    every <= app.collab.schedule.ScheduleEvaluator.MAX_INTERVAL_MINUTES
                ) {
                    "everyMinutes must be 15..${app.collab.schedule.ScheduleEvaluator.MAX_INTERVAL_MINUTES}."
                }
            }
            ScheduleEntry.KIND_DAILY -> {
                require(app.collab.schedule.ScheduleEvaluator.parseLocalTime(entry.localTime) != null) {
                    "localTime must be HH:MM for daily schedules."
                }
            }
            else -> throw IllegalArgumentException("Schedule kind must be interval or daily.")
        }
    }

    private fun cadenceLabel(entry: ScheduleEntry): String = when (entry.kind) {
        ScheduleEntry.KIND_INTERVAL -> "every ${entry.everyMinutes ?: 0} min"
        else -> "daily ${entry.localTime.orEmpty()}"
    }
}

internal fun scheduleJson(entry: ScheduleEntry): JsonObject = buildJsonObject {
    put("id", entry.id)
    put("name", entry.name)
    put("prompt", entry.prompt)
    put("kind", entry.kind)
    entry.everyMinutes?.let { put("everyMinutes", it) }
    entry.localTime?.let { put("localTime", it) }
    entry.projectId?.let { put("projectId", it) }
    put("tier", entry.tier)
    put("enabled", entry.enabled)
    entry.lastRunAt?.let { put("lastRunAt", it) }
    entry.nextRunAt?.let { put("nextRunAt", it) }
    entry.lastStatus?.let { put("lastStatus", it) }
    put("createdAt", entry.createdAt)
}
