package app.collab.data

import app.collab.model.PairedNode
import app.collab.model.WorkerSummary
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class WorkerActivityTrackerTest {
    private class FakeTracker(initial: List<TrackedActiveWorkers> = emptyList()) : WorkerActivityTracker {
        val entries = LinkedHashMap<String, TrackedActiveWorkers>().apply {
            initial.forEach { put(trackedActiveKey(it.nodeId, it.deviceId), it) }
        }
        override suspend fun getTrackedActiveWorkers(nodeId: String, deviceId: String): TrackedActiveWorkers? =
            entries[trackedActiveKey(nodeId, deviceId)]
        override suspend fun listTrackedActiveWorkers(): List<TrackedActiveWorkers> = entries.values.toList()
        override suspend fun setTrackedActiveWorkers(value: TrackedActiveWorkers?) {
            if (value == null) entries.clear()
            else entries[trackedActiveKey(value.nodeId, value.deviceId)] = value
        }
        override suspend fun clearAllTrackedActiveWorkers() { entries.clear() }
        override suspend fun clearTrackedActiveWorkers(nodeId: String, deviceId: String) {
            entries.remove(trackedActiveKey(nodeId, deviceId))
        }
    }

    private val paired = PairedNode(
        nodeId = "node-1",
        nodeName = "Node",
        key = "AQEBAQEBAQEBAQEBAQEBAQEBAQEBAQEBAQEBAQEBAQE=",
        endpoints = listOf(app.collab.model.NodeEndpoint("lan", "ws://10.0.0.2:7443")),
        deviceId = "device-1",
        token = "token",
        pairedAt = 1,
    )

    @Test
    fun mutationTrackingAddsActiveWorkersPerNodeAndIsScopedToIdentity() = runTest {
        val tracker = FakeTracker()
        tracker.trackWorkerMutation(paired, WorkerSummary(id = "w1", status = "queued"))
        assertEquals(
            TrackedActiveWorkers("node-1", "device-1", setOf("w1")),
            tracker.getTrackedActiveWorkers("node-1", "device-1"),
        )
        tracker.trackWorkerMutation(
            paired.copy(endpoints = listOf(app.collab.model.NodeEndpoint("lan", "ws://10.0.0.3:7443"))),
            WorkerSummary(id = "w2", status = "running"),
        )
        assertEquals(setOf("w1", "w2"), tracker.getTrackedActiveWorkers("node-1", "device-1")?.workerIds)

        // A different device or node owns a separate tracked entry.
        tracker.trackWorkerMutation(
            paired.copy(deviceId = "device-2"),
            WorkerSummary(id = "w9", status = "running"),
        )
        assertEquals(
            TrackedActiveWorkers("node-1", "device-2", setOf("w9")),
            tracker.getTrackedActiveWorkers("node-1", "device-2"),
        )
        tracker.trackWorkerMutation(
            paired.copy(nodeId = "node-2"),
            WorkerSummary(id = "w7", status = "queued"),
        )

        tracker.trackWorkerMutation(paired, WorkerSummary(id = "w1", status = "running"))
        assertEquals(
            TrackedActiveWorkers("node-1", "device-1", setOf("w1", "w2")),
            tracker.getTrackedActiveWorkers("node-1", "device-1"),
        )
        tracker.trackWorkerMutation(paired, WorkerSummary(id = "w1", status = "idle"))
        assertEquals(setOf("w2"), tracker.getTrackedActiveWorkers("node-1", "device-1")?.workerIds)
        assertEquals(setOf("w9"), tracker.getTrackedActiveWorkers("node-1", "device-2")?.workerIds)
        assertEquals(setOf("w7"), tracker.getTrackedActiveWorkers("node-2", "device-1")?.workerIds)
        assertEquals(3, tracker.entries.size)
    }

    @Test
    fun mutationTrackingIgnoresUnpairedAndClearRemovesEntries() = runTest {
        val tracker = FakeTracker()
        tracker.trackWorkerMutation(null, WorkerSummary(id = "w1", status = "running"))
        assertTrue(tracker.entries.isEmpty())
        tracker.setTrackedActiveWorkers(TrackedActiveWorkers("node-1", "device-1", setOf("w1")))
        tracker.setTrackedActiveWorkers(TrackedActiveWorkers("node-2", "device-2", setOf("w2")))
        tracker.clearTrackedActiveWorkers("node-1", "device-1")
        assertNull(tracker.getTrackedActiveWorkers("node-1", "device-1"))
        assertEquals(setOf("w2"), tracker.getTrackedActiveWorkers("node-2", "device-2")?.workerIds)
        tracker.setTrackedActiveWorkers(null)
        assertTrue(tracker.entries.isEmpty())
    }

    @Test
    fun concurrentMutationTrackingPreservesBothActiveIds() = runBlocking {
        val tracker = SlowReadTracker()
        coroutineScope {
            launch {
                tracker.trackWorkerMutation(paired, WorkerSummary(id = "w1", status = "running"))
            }
            launch {
                tracker.trackWorkerMutation(paired, WorkerSummary(id = "w2", status = "queued"))
            }
        }
        assertEquals(setOf("w1", "w2"), tracker.getTrackedActiveWorkers("node-1", "device-1")?.workerIds)
    }

    private class SlowReadTracker : WorkerActivityTracker {
        var value: TrackedActiveWorkers? = null
        override suspend fun getTrackedActiveWorkers(nodeId: String, deviceId: String): TrackedActiveWorkers? {
            val snapshot = value
            delay(50)
            return snapshot
        }
        override suspend fun listTrackedActiveWorkers(): List<TrackedActiveWorkers> = listOfNotNull(value)
        override suspend fun setTrackedActiveWorkers(value: TrackedActiveWorkers?) {
            this.value = value
        }
        override suspend fun clearAllTrackedActiveWorkers() { value = null }
        override suspend fun clearTrackedActiveWorkers(nodeId: String, deviceId: String) {
            if (value?.nodeId == nodeId && value?.deviceId == deviceId) value = null
        }
    }
}
