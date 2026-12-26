package app.collab.net

import app.collab.model.ServerEvent
import java.time.Instant
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.decodeFromJsonElement
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class SyncEngineTest {
    private val json = SyncPayloadParser.json

    @Test
    fun parsesWebSocketSnapshotReadyEventAndHttpGetEnvelope() {
        val snapshotFrame = json.parseToJsonElement(
            """{"type":"snapshot","epoch":"e1","headSeq":4,"reset":true,"snapshot":{""" +
                """"projects":[{"id":"p1","name":"Proj","allowWrite":true}],""" +
                """"models":[{"alias":"kimi","name":"Kimi K2","provider":"kimi","modelId":"k2","efforts":["low","high"],"defaultEffort":"low"}],""" +
                """"profiles":[{"id":"prof1","slug":"builder","name":"Builder","intendedUse":"code","prompt":"p","modelAlias":"kimi","effort":"","toolPolicy":"read_write","defaultProjectId":"p1","revision":2,"archived":false}],""" +
                """"workers":[${workerJson("w1", status = "idle", createdAt = "2026-12-26T00:00:00Z", updatedAt = "2026-12-26T00:00:01Z")}]}}""",
        ) as JsonObject
        val parsed = SyncPayloadParser.parse(snapshotFrame) as ParsedSyncPayload.Snapshot
        assertEquals("e1", parsed.snapshot.epoch)
        assertEquals(4L, parsed.snapshot.headSeq)
        assertEquals(1, parsed.snapshot.projects!!.size)
        assertTrue(parsed.snapshot.projects!![0].allowWrite)
        assertEquals(listOf("low", "high"), parsed.snapshot.models!![0].efforts)
        assertEquals(2, parsed.snapshot.profiles!![0].revision)
        val worker = parsed.snapshot.workers!!.single()
        assertEquals("w1", worker.id)
        assertEquals(Instant.parse("2026-12-26T00:00:00Z").toEpochMilli(), worker.createdAt)
        assertEquals(listOf("a/b.kt"), worker.changedPaths)
        assertEquals(listOf("unit"), worker.testEvidence)

        val readyFrame = json.parseToJsonElement(
            """{"type":"ready","epoch":"e1","headSeq":4,"reset":false}""",
        ) as JsonObject
        val ready = SyncPayloadParser.parse(readyFrame) as ParsedSyncPayload.Ready
        assertEquals("e1", ready.epoch)
        assertEquals(4L, ready.headSeq)
        assertFalse(ready.reset)

        val eventFrame = json.parseToJsonElement(
            """{"type":"event","event":{"epoch":"e1","seq":5,"type":"worker.updated","workerId":"w1","occurredAt":"2026-12-26T00:00:02Z","data":${workerJson("w1", status = "running", createdAt = "2026-12-26T00:00:00Z", updatedAt = "2026-12-26T00:00:02Z")}}}""",
        ) as JsonObject
        val eventParsed = SyncPayloadParser.parse(eventFrame) as ParsedSyncPayload.Events
        assertEquals(1, eventParsed.events.size)
        assertEquals(5L, eventParsed.events[0].seq)
        assertEquals("worker.updated", eventParsed.events[0].type)
        assertEquals(Instant.parse("2026-12-26T00:00:02Z").toEpochMilli(), eventParsed.events[0].occurredAt)

        val getEnvelope = json.parseToJsonElement(
            """{"epoch":"e1","headSeq":5,"reset":false,"snapshot":null,"events":[{"epoch":"e1","seq":5,"type":"worker.steer_applied","workerId":"w1","occurredAt":"2026-12-26T00:00:02Z","data":{"requestId":"r1","message":"go"}}]}""",
        ) as JsonObject
        val eventsParsed = SyncPayloadParser.parse(getEnvelope) as ParsedSyncPayload.Events
        assertFalse(eventsParsed.reset)
        assertEquals(5L, eventsParsed.headSeq)
        assertEquals("worker.steer_applied", eventsParsed.events.single().type)

        val combined = json.parseToJsonElement(
            """{"epoch":"e1","headSeq":5,"reset":true,"snapshot":{"projects":[],"models":[],"profiles":[],"workers":[]},"events":[{"epoch":"e1","seq":6,"type":"worker.created","workerId":"w2","occurredAt":"2026-12-26T00:00:03Z","data":${workerJson("w2", status = "queued")}}]}""",
        ) as JsonObject
        val combinedParsed = SyncPayloadParser.parse(combined) as ParsedSyncPayload.Combined
        assertEquals("e1", combinedParsed.snapshot.epoch)
        assertEquals(5L, combinedParsed.snapshot.headSeq)
        assertEquals(1, combinedParsed.events.size)
        assertTrue(combinedParsed.reset)
    }

    @Test
    fun parserRejectsUnknownOrMalformedPayloads() {
        assertThrows(SyncFormatException::class.java) {
            SyncPayloadParser.parse(json.parseToJsonElement("""{"hello":"world"}""") as JsonObject)
        }
        assertThrows(SyncFormatException::class.java) {
            SyncPayloadParser.parse(
                json.parseToJsonElement("""{"events":[{"type":"worker.updated","epoch":"e1"}]}""") as JsonObject,
            )
        }
    }

    @Test
    fun reducerDedupesBySeqDetectsGapsAndEpochChangesAndMergesWorkers() {
        val reducer = SyncReducer()
        val snapshot = SyncSnapshot(
            epoch = "e1",
            headSeq = 0,
            projects = emptyList(),
            models = emptyList(),
            profiles = emptyList(),
            workers = emptyList(),
        )
        val applied = reducer.applySnapshot(snapshot)
        assertEquals("e1", applied.state.epoch)
        assertEquals(0L, applied.state.lastSeq)

        val created = ServerEvent(
            epoch = "e1",
            seq = 1,
            type = "worker.created",
            workerId = "w1",
            occurredAt = 1000,
            data = json.parseToJsonElement(workerJson("w1", status = "queued")).jsonObject,
        )
        val first = reducer.applyEvent(created) as ApplySyncResult.EventApplied
        assertEquals("w1", first.workerChanged?.id)
        assertEquals("queued", first.workerChanged?.status)
        assertFalse(first.workerTerminal)
        assertEquals(1L, first.state.lastSeq)

        assertEquals(ApplySyncResult.DuplicateIgnored, reducer.applyEvent(created))

        val gap = created.copy(seq = 3)
        assertEquals(ApplySyncResult.GapNeedsSnapshot, reducer.applyEvent(gap))

        val epochChange = created.copy(epoch = "e2", seq = 2)
        assertEquals(ApplySyncResult.EpochChangedNeedsSnapshot, reducer.applyEvent(epochChange))

        val updatedRunning = created.copy(
            seq = 2,
            type = "worker.updated",
            occurredAt = 2000,
            data = json.parseToJsonElement(
                workerJson("w1", status = "running", updatedAt = "2026-12-26T00:00:02Z"),
            ).jsonObject,
        )
        val running = reducer.applyEvent(updatedRunning) as ApplySyncResult.EventApplied
        assertEquals("running", running.workerChanged?.status)
        assertFalse(running.workerTerminal)

        val updatedIdle = updatedRunning.copy(
            seq = 3,
            occurredAt = 3000,
            data = json.parseToJsonElement(
                workerJson(
                    "w1",
                    status = "idle",
                    updatedAt = "2026-12-26T00:00:03Z",
                    result = "done",
                ),
            ).jsonObject,
        )
        val idle = reducer.applyEvent(updatedIdle) as ApplySyncResult.EventApplied
        assertEquals("idle", idle.workerChanged?.status)
        assertTrue(idle.workerTerminal)
        assertEquals("running", idle.previousWorker?.status)

        // Same terminal snapshot repeated must not trigger a second wake.
        val repeatedTerminal = updatedIdle.copy(seq = 4)
        val repeated = reducer.applyEvent(repeatedTerminal) as ApplySyncResult.EventApplied
        assertFalse(repeated.workerTerminal)

        // Same-turn terminal updates with changed updatedAt/result/error still must not wake again.
        val duplicateTerminal = updatedIdle.copy(
            seq = 5,
            occurredAt = 4000,
            data = json.parseToJsonElement(
                workerJson(
                    "w1",
                    status = "idle",
                    turn = 2,
                    updatedAt = "2026-12-26T00:00:04Z",
                    result = "changed result",
                    error = "changed error",
                ),
            ).jsonObject,
        )
        val duplicate = reducer.applyEvent(duplicateTerminal) as ApplySyncResult.EventApplied
        assertEquals("changed result", duplicate.workerChanged?.result)
        assertFalse(duplicate.workerTerminal)

        // A genuinely later completed turn wakes exactly once.
        val nextTurnTerminal = duplicateTerminal.copy(
            seq = 6,
            occurredAt = 5000,
            data = json.parseToJsonElement(
                workerJson(
                    "w1",
                    status = "idle",
                    turn = 3,
                    updatedAt = "2026-12-26T00:00:05Z",
                    result = "turn 3 done",
                ),
            ).jsonObject,
        )
        val nextTurn = reducer.applyEvent(nextTurnTerminal) as ApplySyncResult.EventApplied
        assertTrue(nextTurn.workerTerminal)
        val nextTurnRepeated = nextTurnTerminal.copy(
            seq = 7,
            data = json.parseToJsonElement(
                workerJson(
                    "w1",
                    status = "idle",
                    turn = 3,
                    updatedAt = "2026-12-26T00:00:06Z",
                    result = "turn 3 changed",
                ),
            ).jsonObject,
        )
        assertFalse(
            (reducer.applyEvent(nextTurnRepeated) as ApplySyncResult.EventApplied).workerTerminal,
        )

        // Native steer events carry requestId/message only and never change worker fields.
        val steer = ServerEvent(
            epoch = "e1",
            seq = 8,
            type = "worker.steer_applied",
            workerId = "w1",
            occurredAt = 4000,
            data = buildJsonObject {
                put("requestId", "req-1")
                put("message", "focus")
            },
        )
        val steerResult = reducer.applyEvent(steer) as ApplySyncResult.EventApplied
        assertNull(steerResult.workerChanged)
        assertFalse(steerResult.workerTerminal)
        assertEquals(8L, steerResult.state.lastSeq)
    }

    @Test
    fun reducerPreservesAuthoritativeSameMillisecondOrderOnSnapshotUpdatesAndNewWorkers() {
        val reducer = SyncReducer()
        // w-z was created first at .000000001Z; w-a second at .000000002Z. Both truncate to the
        // same epoch millisecond, while server authoritative order is created_at ASC, id ASC.
        val workers = listOf("w-z", "w-a").map { id ->
            json.decodeFromJsonElement(
                app.collab.model.WorkerSnapshot.serializer(),
                json.parseToJsonElement(
                    workerJson(
                        id,
                        status = "queued",
                        createdAt = if (id == "w-z") {
                            "2026-12-26T00:00:01.000000001Z"
                        } else {
                            "2026-12-26T00:00:01.000000002Z"
                        },
                    ),
                ),
            )
        }
        assertEquals("same millisecond fixture", workers[0].createdAt, workers[1].createdAt)
        val state = reducer.applySnapshot(
            SyncSnapshot("e1", 10, emptyList(), emptyList(), emptyList(), workers),
        ).state
        assertEquals(listOf("w-z", "w-a"), state.workers.map { it.id })
        assertEquals(10L, state.lastSeq)
        assertEquals(10L, state.headSeq)

        // Status update of the second worker replaces it in place; it must not jump by id or ms.
        val partial = ServerEvent(
            epoch = "e1",
            seq = 11,
            type = "worker.updated",
            workerId = "w-a",
            occurredAt = 5000,
            data = buildJsonObject {
                put("status", JsonPrimitive("running"))
                put("currentActivity", JsonPrimitive("testing"))
                put("updatedAt", JsonPrimitive("2026-12-26T00:00:05Z"))
            },
        )
        val result = reducer.applyEvent(partial) as ApplySyncResult.EventApplied
        assertEquals("running", result.workerChanged?.status)
        assertEquals("testing", result.workerChanged?.currentActivity)
        assertEquals("Builder", result.workerChanged?.name)
        assertEquals(listOf("w-z", "w-a"), result.state.workers.map { it.id })

        // A genuinely new worker is appended to the existing list even with an earlier timestamp.
        val created = ServerEvent(
            epoch = "e1",
            seq = 12,
            type = "worker.created",
            workerId = "w-new",
            occurredAt = 6000,
            data = json.parseToJsonElement(
                workerJson("w-new", status = "queued", createdAt = "2026-12-26T00:00:00Z"),
            ).jsonObject,
        )
        val afterCreate = reducer.applyEvent(created) as ApplySyncResult.EventApplied
        assertEquals(listOf("w-z", "w-a", "w-new"), afterCreate.state.workers.map { it.id })

        // A later authoritative snapshot may carry a different order; preserve it as received.
        val snapshotOrder = listOf("w-new", "w-a", "w-z").map { id ->
            workers.first { it.id == id || it.id == "w-z" }.copy(id = id)
        }
        val replaced = reducer.applySnapshot(
            SyncSnapshot("e1", 20, emptyList(), emptyList(), emptyList(), snapshotOrder),
        ).state
        assertEquals(listOf("w-new", "w-a", "w-z"), replaced.workers.map { it.id })
    }

    private fun workerJson(
        id: String,
        status: String,
        createdAt: String = "2026-12-26T00:00:00Z",
        updatedAt: String = "2026-12-26T00:00:00Z",
        result: String = "",
        error: String = "",
        turn: Int = 2,
    ): String {
        return """{"id":"$id","projectId":"p1","profileId":"prof1","profileRevision":1,"name":"Builder","modelAlias":"kimi","modelName":"Kimi K2","effort":"high","toolPolicy":"read_write","brief":"Build it","status":"$status","currentActivity":"working","turn":$turn,"createdAt":"$createdAt","updatedAt":"$updatedAt","result":"$result","error":"$error","changedPaths":["a/b.kt"],"testEvidence":["unit"]}"""
    }
}
