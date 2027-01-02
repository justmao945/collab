package app.collab.director

import app.collab.data.MemoryEntry
import app.collab.data.MemoryKinds
import app.collab.data.MemoryStore
import app.collab.data.ScheduleStore
import app.collab.data.ScopedMemory
import app.collab.schedule.ScheduleEntry
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/** Memory and scheduled-task tools; both persist only phone-local settings-KV JSON. */
internal class DirectorMemoryTools(
    private val memory: MemoryStore,
    private val schedules: ScheduleStore,
    private val maintenance: MemoryMaintenance,
) {
    suspend fun memoryTool(action: String, args: JsonObject): String = when (action) {
        MEMORY_ACTION_WRITE -> memoryWrite(args)
        MEMORY_ACTION_READ -> memoryRead(args)
        MEMORY_ACTION_FORGET -> memoryForget(args)
        MEMORY_ACTION_SEARCH -> memorySearch(args)
        MEMORY_ACTION_CONSOLIDATE -> memoryConsolidate()
        else -> throw IllegalArgumentException("Unsupported memory action '$action'.")
    }

    suspend fun scheduleTool(action: String, args: JsonObject): String = when (action) {
        SCHEDULE_ACTION_ADD -> scheduleAdd(args)
        SCHEDULE_ACTION_LIST -> scheduleList()
        SCHEDULE_ACTION_GET -> scheduleGet(args)
        SCHEDULE_ACTION_UPDATE -> scheduleUpdate(args)
        SCHEDULE_ACTION_CANCEL -> scheduleCancel(args)
        else -> throw IllegalArgumentException("Unsupported schedule action '$action'.")
    }

    private suspend fun memoryWrite(args: JsonObject): String {
        val key = args.requireString("key")
        val value = args.requireString("value")
        val projectId = optionalProjectId(args)
        val kind = args.optionalString("kind")?.trim()?.takeIf { it.isNotEmpty() } ?: MemoryKinds.FACT
        val importance = args.optionalInt("importance") ?: 3
        val confidence = args.optionalDouble("confidence") ?: 0.8
        val tags = args.optionalStringArray("tags", MemoryStore.MAX_TAGS) ?: emptyList()
        val entry = memory.write(
            key = key,
            value = value,
            projectId = projectId,
            kind = kind,
            importance = importance,
            confidence = confidence,
            tags = tags,
            source = MemoryStore.SOURCE_ASSISTANT,
        )
        return buildJsonObject {
            put(
                "memory",
                memoryEntryJson(entry, projectId),
            )
        }.toString()
    }

    private suspend fun memoryRead(args: JsonObject): String {
        val projectId = optionalProjectId(args)
        val entries = memory.list(projectId)
        return buildJsonObject {
            put(
                "memories",
                buildJsonArray {
                    for (scoped in entries) add(memoryEntryJson(scoped.entry, scoped.projectId))
                },
            )
        }.toString()
    }

    private suspend fun memoryForget(args: JsonObject): String {
        val key = args.requireString("key")
        val projectId = optionalProjectId(args)
        if (!memory.forget(key, projectId)) {
            return toolErrorJson("not_found", "Memory entry not found.")
        }
        return buildJsonObject {
            put("deleted", true)
            put("key", key)
            if (projectId != null) put("projectId", projectId)
        }.toString()
    }

    private suspend fun memorySearch(args: JsonObject): String {
        val query = args.requireString("query")
        val projectId = optionalProjectId(args)
        val topK = args.optionalInt("top_k") ?: MemoryStore.MAX_TOP_K
        val maxTokens = args.optionalInt("max_tokens") ?: MemoryStore.MAX_SEARCH_TOKENS
        val recencyDays = args.optionalInt("recency_window_days") ?: MemoryStore.DEFAULT_RECENCY_DAYS
        val result = memory.search(
            query = query,
            projectId = projectId,
            topK = topK,
            maxTokens = maxTokens,
            recencyWindowDays = recencyDays,
        )
        return buildJsonObject {
            put(
                "memories",
                buildJsonArray {
                    for (scoped: ScopedMemory in result.entries) {
                        add(memoryEntryJson(scoped.entry, scoped.projectId))
                    }
                },
            )
            put("count", result.entries.size)
            put("tokens", result.tokens)
        }.toString()
    }

    private suspend fun memoryConsolidate(): String {
        val result = maintenance.consolidate()
        return buildJsonObject {
            put("ok", result.success)
            put("merges", result.merges)
            put("removedKeys", result.removedKeys)
            put("written", result.written)
            put("forgotten", result.forgotten)
            put("toolCalls", result.toolCalls)
            put("report", result.report)
        }.toString()
    }

    private suspend fun scheduleAdd(args: JsonObject): String {
        val name = args.requireString("name").trim()
        val prompt = args.requireString("prompt").trim()
        val kind = args.requireString("kind").trim()
        val everyMinutes = args.optionalInt("everyMinutes")
        val localTime = args.optionalString("localTime")
        val projectId = optionalProjectId(args)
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
        validateSchedule(candidate)
        val created = schedules.add(candidate)
        return buildJsonObject { put("schedule", scheduleJson(created)) }.toString()
    }

    private suspend fun scheduleList(): String {
        val entries = schedules.snapshot().sortedBy { it.createdAt }
        return buildJsonObject {
            put("schedules", buildJsonArray { entries.forEach { add(scheduleJson(it)) } })
        }.toString()
    }

    private suspend fun scheduleGet(args: JsonObject): String {
        val id = args.requireString("id").trim()
        val entry = schedules.get(id) ?: return toolErrorJson("not_found", "Schedule not found.")
        return buildJsonObject { put("schedule", scheduleJson(entry)) }.toString()
    }

    private suspend fun scheduleUpdate(args: JsonObject): String {
        val id = args.requireString("id").trim()
        val existing = schedules.get(id) ?: return toolErrorJson("not_found", "Schedule not found.")
        if (existing.builtin) {
            val extra = args.keys - setOf("action", "id", "enabled", "localTime")
            if (extra.isNotEmpty()) {
                return toolErrorJson(
                    "invalid_arguments",
                    "Builtin schedule only allows enabled and localTime updates.",
                )
            }
            val updated = schedules.update(id) { current ->
                current.copy(
                    localTime = if ("localTime" in args) {
                        args.optionalString("localTime")
                    } else {
                        current.localTime
                    },
                    enabled = if ("enabled" in args) {
                        args.optionalBoolean("enabled")
                            ?: throw IllegalArgumentException("enabled must be a boolean.")
                    } else {
                        current.enabled
                    },
                )
            } ?: return toolErrorJson("not_found", "Schedule not found.")
            return buildJsonObject { put("schedule", scheduleJson(updated)) }.toString()
        }
        val updated = schedules.update(id) { current ->
            current.copy(
                name = if ("name" in args) args.requireString("name").trim() else current.name,
                prompt = if ("prompt" in args) args.requireString("prompt").trim() else current.prompt,
                kind = if ("kind" in args) args.requireString("kind").trim() else current.kind,
                everyMinutes = if ("everyMinutes" in args) {
                    args.optionalInt("everyMinutes")
                } else {
                    current.everyMinutes
                },
                localTime = if ("localTime" in args) {
                    args.optionalString("localTime")
                } else {
                    current.localTime
                },
                projectId = if ("projectId" in args) {
                    args.optionalString("projectId")?.trim()?.takeIf { it.isNotEmpty() }
                } else {
                    current.projectId
                },
                tier = if ("tier" in args) {
                    args.optionalString("tier")?.trim()?.takeIf { it.isNotEmpty() } ?: current.tier
                } else {
                    current.tier
                },
                enabled = if ("enabled" in args) {
                    args.optionalBoolean("enabled")
                        ?: throw IllegalArgumentException("enabled must be a boolean.")
                } else {
                    current.enabled
                },
            )
        } ?: return toolErrorJson("not_found", "Schedule not found.")
        if (updated.id != existing.id) return toolErrorJson("not_found", "Schedule not found.")
        return buildJsonObject { put("schedule", scheduleJson(updated)) }.toString()
    }

    private suspend fun scheduleCancel(args: JsonObject): String {
        val id = args.requireString("id").trim()
        val existing = schedules.get(id) ?: return toolErrorJson("not_found", "Schedule not found.")
        if (existing.builtin) {
            return toolErrorJson("builtin_schedule", "builtin schedule cannot be deleted")
        }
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

    private fun optionalProjectId(args: JsonObject): String? =
        args.optionalString("projectId")?.trim()?.takeIf { it.isNotEmpty() }

    private fun memoryEntryJson(entry: MemoryEntry, projectId: String?): JsonObject = buildJsonObject {
        put("key", entry.key)
        put("value", entry.value)
        put("kind", entry.kind)
        put("importance", entry.importance)
        put("confidence", entry.confidence)
        put("source", entry.source)
        if (entry.sourceWorkerId.isNotEmpty()) put("sourceWorkerId", entry.sourceWorkerId)
        put("tags", buildJsonArray { entry.tags.forEach { add(kotlinx.serialization.json.JsonPrimitive(it)) } })
        put("createdAt", entry.createdAt)
        put("updatedAt", entry.updatedAt)
        put("lastUsedAt", entry.lastUsedAt)
        put("useCount", entry.useCount)
        if (projectId != null) put("projectId", projectId)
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
    put("builtin", entry.builtin)
    entry.lastRunAt?.let { put("lastRunAt", it) }
    entry.nextRunAt?.let { put("nextRunAt", it) }
    entry.lastStatus?.let { put("lastStatus", it) }
    put("createdAt", entry.createdAt)
}
