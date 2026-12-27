package app.collab.net

import app.collab.model.ChildProfile
import app.collab.model.ModelInfo
import app.collab.model.ProjectInfo
import app.collab.model.NodeEvent
import app.collab.model.TERMINAL_WORKER_STATUSES
import app.collab.model.WorkerSnapshot
import java.time.Instant
import java.time.OffsetDateTime
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.decodeFromJsonElement
import kotlinx.serialization.json.encodeToJsonElement
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put

class SyncFormatException(message: String, cause: Throwable? = null) : Exception(message, cause)

data class SyncStatus(
    val syncing: Boolean = false,
    val connected: Boolean = false,
    val usingWebSocket: Boolean = false,
    val lastSyncedAt: Long = 0,
    val lastError: String? = null,
)

data class SyncSnapshot(
    val epoch: String,
    val headSeq: Long,
    val projects: List<ProjectInfo>?,
    val models: List<ModelInfo>?,
    val profiles: List<ChildProfile>?,
    val workers: List<WorkerSnapshot>?,
)

sealed interface ParsedSyncPayload {
    data class Snapshot(val snapshot: SyncSnapshot) : ParsedSyncPayload
    data class Events(
        val epoch: String?,
        val headSeq: Long?,
        val reset: Boolean,
        val events: List<NodeEvent>,
    ) : ParsedSyncPayload

    data class Combined(
        val snapshot: SyncSnapshot,
        val epoch: String?,
        val headSeq: Long?,
        val reset: Boolean,
        val events: List<NodeEvent>,
    ) : ParsedSyncPayload

    data class Ready(
        val epoch: String,
        val headSeq: Long,
        val reset: Boolean,
    ) : ParsedSyncPayload
}

/**
 * Parses every finalized events transport shape:
 * - WS snapshot frame: {type:"snapshot", epoch, headSeq, reset, snapshot:{projects,models,profiles,workers}}
 * - WS ready frame: {type:"ready", epoch, headSeq, reset:false}
 * - WS event frame: {type:"event", event:{epoch,seq,type,workerId,occurredAt,data}}
 * - GET /v1/events: {epoch, headSeq, reset, snapshot|null, events:[...]}
 */
object SyncPayloadParser {
    val json: Json = Json {
        ignoreUnknownKeys = true
        isLenient = true
        coerceInputValues = true
        encodeDefaults = true
        explicitNulls = false
    }

    fun parse(payload: JsonObject): ParsedSyncPayload {
        val outerEpoch = payload.stringOrNull("epoch")
        val outerHead = payload.longOrNull("headSeq")
        val reset = (payload["reset"] as? JsonPrimitive)?.booleanOrNull ?: false
        val type = payload.stringOrNull("type")
        val eventsArray = payload["events"] as? JsonArray

        val nestedSnapshot = payload["snapshot"] as? JsonObject
        if (nestedSnapshot != null) {
            val snapshot = parseSnapshot(nestedSnapshot, outerEpoch, outerHead)
            val events = eventsArray?.let { parseEvents(it, outerEpoch) }.orEmpty()
            return if (events.isNotEmpty()) {
                ParsedSyncPayload.Combined(snapshot, outerEpoch, outerHead, reset, events)
            } else {
                ParsedSyncPayload.Snapshot(snapshot)
            }
        }

        val singleEvent = payload["event"] as? JsonObject
        if (singleEvent != null) {
            return ParsedSyncPayload.Events(
                epoch = outerEpoch ?: singleEvent.stringOrNull("epoch"),
                headSeq = outerHead,
                reset = reset,
                events = listOf(parseEvent(singleEvent, outerEpoch)),
            )
        }

        if (eventsArray != null) {
            return ParsedSyncPayload.Events(
                epoch = outerEpoch,
                headSeq = outerHead,
                reset = reset,
                events = parseEvents(eventsArray, outerEpoch),
            )
        }

        if (type == "ready") {
            return ParsedSyncPayload.Ready(
                epoch = outerEpoch.orEmpty(),
                headSeq = outerHead ?: 0L,
                reset = reset,
            )
        }

        if (type == "snapshot" || looksLikeSnapshot(payload)) {
            val snapshot = parseSnapshot(payload, outerEpoch, outerHead)
            return ParsedSyncPayload.Snapshot(snapshot)
        }

        if (payload.containsKey("seq") && payload.containsKey("type")) {
            val event = parseEvent(payload, outerEpoch)
            return ParsedSyncPayload.Events(
                epoch = outerEpoch ?: event.epoch,
                headSeq = outerHead,
                reset = reset,
                events = listOf(event),
            )
        }

        throw SyncFormatException("Unrecognized events payload.")
    }

    private fun looksLikeSnapshot(obj: JsonObject): Boolean {
        if (obj.containsKey("events")) return false
        if (obj.containsKey("seq") && obj.containsKey("type")) return false
        return obj.containsKey("projects") ||
            obj.containsKey("models") ||
            obj.containsKey("profiles") ||
            obj.containsKey("workers")
    }

    private fun parseSnapshot(
        obj: JsonObject,
        fallbackEpoch: String?,
        fallbackHeadSeq: Long?,
    ): SyncSnapshot {
        val epoch = obj.stringOrNull("epoch") ?: fallbackEpoch ?: ""
        val headSeq = obj.longOrNull("headSeq")
            ?: obj.longOrNull("seq")
            ?: fallbackHeadSeq
            ?: 0L
        val projects = (obj["projects"] as? JsonArray)?.mapNotNull { element ->
            decodeOrNull(ProjectInfo.serializer(), element)
        }
        val models = (obj["models"] as? JsonArray)?.mapNotNull { element ->
            decodeOrNull(ModelInfo.serializer(), element)
        }
        val profiles = (obj["profiles"] as? JsonArray)?.mapNotNull { element ->
            decodeOrNull(ChildProfile.serializer(), element)
        }
        val workers = (obj["workers"] as? JsonArray)?.mapNotNull { element ->
            decodeOrNull(WorkerSnapshot.serializer(), element)
        }
        return SyncSnapshot(
            epoch = epoch,
            headSeq = headSeq,
            projects = projects,
            models = models,
            profiles = profiles,
            workers = workers,
        )
    }

    private fun parseEvents(array: JsonArray, fallbackEpoch: String?): List<NodeEvent> {
        return array.map { element ->
            val obj = element as? JsonObject
                ?: throw SyncFormatException("Event entry must be a JSON object.")
            parseEvent(obj, fallbackEpoch)
        }
    }

    private fun parseEvent(obj: JsonObject, fallbackEpoch: String?): NodeEvent {
        val dataElement = obj["data"]
        val data = when (dataElement) {
            is JsonObject -> dataElement
            is JsonNull, null -> null
            else -> buildJsonObject { put("value", dataElement) }
        }
        return NodeEvent(
            epoch = obj.stringOrNull("epoch") ?: fallbackEpoch ?: "",
            seq = obj.longOrNull("seq") ?: throw SyncFormatException("Event is missing seq."),
            type = obj.stringOrNull("type").orEmpty(),
            workerId = obj.stringOrNull("workerId"),
            occurredAt = timestampMillis(obj["occurredAt"]),
            data = data,
        )
    }

    private fun timestampMillis(element: JsonElement?): Long {
        val primitive = element as? JsonPrimitive ?: return 0L
        if (primitive is JsonNull) return 0L
        if (!primitive.isString) return primitive.longOrNull ?: 0L
        val raw = primitive.content.trim()
        if (raw.isEmpty()) return 0L
        return raw.toLongOrNull()
            ?: runCatching { Instant.parse(raw).toEpochMilli() }
                .recoverCatching { OffsetDateTime.parse(raw).toInstant().toEpochMilli() }
                .getOrDefault(0L)
    }

    private fun <T> decodeOrNull(
        serializer: kotlinx.serialization.KSerializer<T>,
        element: JsonElement,
    ): T? = runCatching { json.decodeFromJsonElement(serializer, element) }.getOrNull()

    private fun JsonObject.stringOrNull(key: String): String? {
        val primitive = this[key] as? JsonPrimitive ?: return null
        if (primitive is JsonNull || !primitive.isString) return null
        return primitive.content
    }

    private fun JsonObject.longOrNull(key: String): Long? {
        val primitive = this[key] as? JsonPrimitive ?: return null
        if (primitive is JsonNull) return null
        return primitive.longOrNull ?: primitive.intOrNull?.toLong()
    }
}

data class SyncCacheState(
    val epoch: String? = null,
    val lastSeq: Long = 0,
    val headSeq: Long = 0,
    val projects: List<ProjectInfo> = emptyList(),
    val models: List<ModelInfo> = emptyList(),
    val profiles: List<ChildProfile> = emptyList(),
    val workers: List<WorkerSnapshot> = emptyList(),
)

sealed interface ApplySyncResult {
    data class SnapshotApplied(val state: SyncCacheState) : ApplySyncResult
    data class EventApplied(
        val state: SyncCacheState,
        val workerChanged: WorkerSnapshot?,
        val previousWorker: WorkerSnapshot?,
        val workerTerminal: Boolean,
        val needsRefresh: Boolean,
    ) : ApplySyncResult

    data object DuplicateIgnored : ApplySyncResult
    data object GapNeedsSnapshot : ApplySyncResult
    data object EpochChangedNeedsSnapshot : ApplySyncResult
}

/**
 * Deterministic reducer for Agent Node snapshot/event application. Dedupes by seq, detects gaps and
 * epoch changes (which require resetting caches and re-snapshotting), and merges worker updates.
 */
class SyncReducer(initialState: SyncCacheState = SyncCacheState()) {
    var state: SyncCacheState = initialState
        private set

    fun reset(newState: SyncCacheState = SyncCacheState()) {
        state = newState
    }

    fun applySnapshot(snapshot: SyncSnapshot): ApplySyncResult.SnapshotApplied {
        val next = SyncCacheState(
            epoch = snapshot.epoch,
            lastSeq = snapshot.headSeq,
            headSeq = snapshot.headSeq,
            projects = snapshot.projects.orEmpty(),
            models = snapshot.models.orEmpty(),
            profiles = snapshot.profiles.orEmpty(),
            // Snapshot arrays are authoritative creation/list order; never re-sort by lossy ms.
            workers = snapshot.workers.orEmpty(),
        )
        state = next
        return ApplySyncResult.SnapshotApplied(next)
    }

    fun applyEvent(event: NodeEvent): ApplySyncResult {
        val current = state
        if (event.seq <= 0) return ApplySyncResult.DuplicateIgnored
        if (current.epoch != null) {
            if (event.epoch != current.epoch) return ApplySyncResult.EpochChangedNeedsSnapshot
            if (event.seq <= current.lastSeq) return ApplySyncResult.DuplicateIgnored
            if (event.seq != current.lastSeq + 1) return ApplySyncResult.GapNeedsSnapshot
        } else {
            if (event.seq > 1) return ApplySyncResult.GapNeedsSnapshot
        }

        val newEpoch = event.epoch.ifBlank { current.epoch.orEmpty() }
        var next = current.copy(
            epoch = newEpoch,
            lastSeq = event.seq,
            headSeq = maxOf(current.headSeq, event.seq),
        )
        var workerChanged: WorkerSnapshot? = null
        var previousWorker: WorkerSnapshot? = null
        var workerTerminal = false
        var needsRefresh = false

        val type = event.type.lowercase()
        val workerId = event.workerId?.takeIf { it.isNotBlank() }
        if (type.contains("worker") || workerId != null) {
            val existing = workerId?.let { id -> current.workers.firstOrNull { it.id == id } }
            val worker = mergeWorker(event, existing)
            if (worker != null) {
                previousWorker = existing
                workerChanged = worker
                val existingIndex = current.workers.indexOfFirst { it.id == worker.id }
                val updatedWorkers = if (existingIndex >= 0) {
                    // Replace in place; status updates never reorder the immutable worker list.
                    current.workers.toMutableList().also { it[existingIndex] = worker }
                } else {
                    // Genuinely new worker: append after all existing entries.
                    current.workers + worker
                }
                next = next.copy(workers = updatedWorkers)
                workerTerminal = isNewTerminalCompletion(existing, worker)
            }
        } else if (
            type.contains("project") ||
            type.contains("profile") ||
            type.contains("model")
        ) {
            needsRefresh = true
        }

        state = next
        return ApplySyncResult.EventApplied(
            state = next,
            workerChanged = workerChanged,
            previousWorker = previousWorker,
            workerTerminal = workerTerminal,
            needsRefresh = needsRefresh,
        )
    }

    /**
     * Terminal updates are deduped by completion identity (worker id + completed turn + terminal
     * status), not by mutable fields such as updatedAt/result/error. Repeating a terminal update
     * for the same turn/status never wakes the Director again; a genuinely later turn does.
     */
    private fun isNewTerminalCompletion(existing: WorkerSnapshot?, worker: WorkerSnapshot): Boolean {
        if (worker.status !in TERMINAL_WORKER_STATUSES) return false
        if (existing == null) return true
        if (existing.status !in TERMINAL_WORKER_STATUSES) return true
        if (worker.turn > existing.turn) return true
        if (worker.turn < existing.turn) return false
        // Same turn: a changed terminal status (e.g. an explicitly cancelled reopen) is a new outcome.
        return existing.status != worker.status
    }

    private fun mergeWorker(event: NodeEvent, existing: WorkerSnapshot?): WorkerSnapshot? {
        val type = event.type.lowercase()
        // Steer accepted/applied events carry {requestId,message}, not a worker snapshot.
        if (type.contains("steer")) return null
        val explicitWorker = event.data?.get("worker") as? JsonObject
        if (explicitWorker != null) {
            return decodeWorker(explicitWorker, event.workerId)
        }
        val data = event.data ?: return null
        if (existing == null && data["status"] == null) return null
        val serializer = WorkerSnapshot.serializer()
        val existingJson = existing?.let {
            runCatching { SyncPayloadParser.json.encodeToJsonElement(serializer, it) as JsonObject }
                .getOrNull()
        } ?: JsonObject(emptyMap())
        val merged = buildJsonObject {
            for ((key, value) in existingJson) put(key, value)
            for ((key, value) in data) {
                if (key == "worker") continue
                put(key, value)
            }
            val id = existing?.id?.takeIf { it.isNotBlank() }
                ?: event.workerId?.takeIf { it.isNotBlank() }
                ?: data.stringOrNull("id")
            if (id != null) put("id", JsonPrimitive(id))
        }
        return decodeWorker(merged, event.workerId ?: existing?.id)
    }

    private fun decodeWorker(obj: JsonObject, fallbackId: String?): WorkerSnapshot? {
        val decoded = runCatching {
            SyncPayloadParser.json.decodeFromJsonElement(WorkerSnapshot.serializer(), obj)
        }.getOrNull() ?: return null
        val id = decoded.id.ifBlank { fallbackId.orEmpty() }
        if (id.isBlank()) return null
        return if (id == decoded.id) decoded else decoded.copy(id = id)
    }

    private fun JsonObject.stringOrNull(key: String): String? {
        val primitive = this[key] as? JsonPrimitive ?: return null
        if (primitive is JsonNull || !primitive.isString) return null
        return primitive.content
    }

}
