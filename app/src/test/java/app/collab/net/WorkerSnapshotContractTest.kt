package app.collab.net

import app.collab.model.WorkerSnapshot
import java.time.Instant
import kotlinx.serialization.json.decodeFromJsonElement
import kotlinx.serialization.json.jsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class WorkerSnapshotContractTest {
    private val json = SyncPayloadParser.json

    private fun decode(raw: String): WorkerSnapshot =
        json.decodeFromJsonElement(WorkerSnapshot.serializer(), json.parseToJsonElement(raw))

    @Test
    fun decodesRealWorkerUsageTimingContextWindowAndTimestamps() {
        val worker = decode(
            """{
              "id":"w1","projectId":"p1","profileId":"prof","profileRevision":2,
              "name":"Builder","modelAlias":"k3","modelName":"Kimi K3.1 Pro","effort":"high",
              "brief":"task","status":"running","currentActivity":"Responding","turn":2,
              "createdAt":"2026-12-26T00:00:00Z","updatedAt":"2026-12-26T00:00:05Z",
              "startedAt":"2026-12-26T00:00:01Z","finishedAt":"2026-12-26T00:00:05Z",
              "contextWindow":1048576,
              "usage":{"input":250,"output":40,"cache":50,"cacheRate":20,"requests":2,"context":150,"outputRate":26.666666666666668},
              "result":"","error":"","changedPaths":[],"testEvidence":[]
            }""",
        )
        assertEquals(2, worker.usage.requests)
        assertEquals(250, worker.usage.input)
        assertEquals(40, worker.usage.output)
        assertEquals(50, worker.usage.cache)
        assertEquals(20.0, worker.usage.cacheRate, 0.0)
        assertEquals(150, worker.usage.context)
        assertEquals(26.666666666666668, worker.usage.outputRate!!, 1e-9)
        assertEquals(1_048_576, worker.contextWindow)
        assertEquals(Instant.parse("2026-12-26T00:00:01Z").toEpochMilli(), worker.startedAt)
        assertEquals(Instant.parse("2026-12-26T00:00:05Z").toEpochMilli(), worker.finishedAt)
    }

    @Test
    fun omittedUsageAndOptionalMetricsDecodeToUnavailableDefaults() {
        val worker = decode(
            """{"id":"w1","projectId":"p1","profileId":"prof","status":"queued","usage":{"input":0,"output":0,"cache":0,"cacheRate":0,"requests":0}}""",
        )
        assertEquals(0, worker.usage.requests)
        assertNull(worker.usage.context)
        assertNull(worker.usage.outputRate)
        assertEquals(0, worker.contextWindow)
        assertEquals(0L, worker.startedAt)
        assertEquals(0L, worker.finishedAt)

        val legacyFree = decode("""{"id":"w2"}""")
        assertEquals(0, legacyFree.usage.requests)
        assertNull(legacyFree.usage.context)
        assertNull(legacyFree.usage.outputRate)
    }

    @Test
    fun reducerMergesWorkerSnapshotsCarryingUsageAndTiming() {
        val reducer = SyncReducer()
        reducer.applySnapshot(
            SyncSnapshot(
                epoch = "e1",
                headSeq = 0,
                projects = emptyList(),
                models = emptyList(),
                profiles = emptyList(),
                workers = emptyList(),
            ),
        )
        val created = json.parseToJsonElement(
            """{"epoch":"e1","seq":1,"type":"worker.created","workerId":"w1","occurredAt":"2026-12-26T00:00:01Z","data":{
              "id":"w1","projectId":"p1","profileId":"prof","profileRevision":1,"name":"Builder",
              "modelAlias":"m1","modelName":"Model One","effort":"high","brief":"task","status":"running",
              "currentActivity":"Thinking","turn":1,"createdAt":"2026-12-26T00:00:00Z","updatedAt":"2026-12-26T00:00:01Z",
              "contextWindow":1000000,"startedAt":"2026-12-26T00:00:01Z",
              "usage":{"input":100,"output":10,"cache":20,"cacheRate":20,"requests":1,"context":100,"outputRate":20},
              "changedPaths":[],"testEvidence":[]}}""",
        ).jsonObject
        val parsedCreated = (SyncPayloadParser.parse(created) as ParsedSyncPayload.Events).events.single()
        val first = reducer.applyEvent(parsedCreated) as ApplySyncResult.EventApplied
        val firstWorker = first.workerChanged!!
        assertEquals(1_000_000, firstWorker.contextWindow)
        assertEquals(100, firstWorker.usage.context)
        assertEquals(20.0, firstWorker.usage.outputRate!!, 1e-9)
        assertEquals(Instant.parse("2026-12-26T00:00:01Z").toEpochMilli(), firstWorker.startedAt)

        val updated = json.parseToJsonElement(
            """{"epoch":"e1","seq":2,"type":"worker.updated","workerId":"w1","occurredAt":"2026-12-26T00:00:02Z","data":{
              "id":"w1","projectId":"p1","profileId":"prof","profileRevision":1,"name":"Builder",
              "modelAlias":"m1","modelName":"Model One","effort":"high","brief":"task","status":"idle",
              "currentActivity":"","turn":2,"createdAt":"2026-12-26T00:00:00Z","updatedAt":"2026-12-26T00:00:02Z",
              "finishedAt":"2026-12-26T00:00:02Z","contextWindow":1000000,"startedAt":"2026-12-26T00:00:01Z",
              "usage":{"input":250,"output":40,"cache":50,"cacheRate":20,"requests":2,"context":150,"outputRate":26.666666666666668},
              "result":"done","error":"","changedPaths":[],"testEvidence":[]}}""",
        ).jsonObject
        val parsedUpdated = (SyncPayloadParser.parse(updated) as ParsedSyncPayload.Events).events.single()
        val second = reducer.applyEvent(parsedUpdated) as ApplySyncResult.EventApplied
        val finalWorker = second.workerChanged!!
        assertEquals("idle", finalWorker.status)
        assertEquals(2, finalWorker.usage.requests)
        assertEquals(150, finalWorker.usage.context)
        assertEquals(26.666666666666668, finalWorker.usage.outputRate!!, 1e-9)
        assertEquals(Instant.parse("2026-12-26T00:00:02Z").toEpochMilli(), finalWorker.finishedAt)
    }
}
