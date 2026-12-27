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
import org.junit.Test

class WorkerActivityTrackerTest {
    private class FakeTracker(initial: TrackedActiveWorkers? = null) : WorkerActivityTracker {
        var value: TrackedActiveWorkers? = initial
        override suspend fun getTrackedActiveWorkers(): TrackedActiveWorkers? = value
        override suspend fun setTrackedActiveWorkers(value: TrackedActiveWorkers?) {
            this.value = value
        }
    }

    private val paired = PairedNode(
        nodeId = "node-1",
        origin = "http://10.0.0.2:7443",
        nodeName = "Node",
        deviceId = "device-1",
        token = "token",
        pairedAt = 1,
    )

    @Test
    fun mutationTrackingAddsActiveWorkersAndIsScopedToCurrentIdentity() = runTest {
        val tracker = FakeTracker()
        tracker.trackWorkerMutation(paired, WorkerSummary(id = "w1", status = "queued"))
        assertEquals(
            TrackedActiveWorkers("node-1", "device-1", setOf("w1")),
            tracker.value,
        )
        tracker.trackWorkerMutation(
            paired.copy(origin = "http://10.0.0.3:7443"),
            WorkerSummary(id = "w2", status = "running"),
        )
        assertEquals(setOf("w1", "w2"), tracker.value?.workerIds)

        // A different node/device owns a fresh active set.
        tracker.trackWorkerMutation(
            paired.copy(deviceId = "device-2"),
            WorkerSummary(id = "w9", status = "running"),
        )
        assertEquals(
            TrackedActiveWorkers("node-1", "device-2", setOf("w9")),
            tracker.value,
        )

        tracker.trackWorkerMutation(paired, WorkerSummary(id = "w1", status = "running"))
        assertEquals(TrackedActiveWorkers("node-1", "device-1", setOf("w1")), tracker.value)
        tracker.trackWorkerMutation(paired, WorkerSummary(id = "w1", status = "idle"))
        assertEquals(setOf<String>(), tracker.value?.workerIds)
    }

    @Test
    fun mutationTrackingIgnoresUnpairedAndClearDeletesMetadata() = runTest {
        val tracker = FakeTracker()
        tracker.trackWorkerMutation(null, WorkerSummary(id = "w1", status = "running"))
        assertNull(tracker.value)
        tracker.setTrackedActiveWorkers(TrackedActiveWorkers("node-1", "device-1", setOf("w1")))
        tracker.setTrackedActiveWorkers(null)
        assertNull(tracker.value)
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
        assertEquals(setOf("w1", "w2"), tracker.value?.workerIds)
    }

    private class SlowReadTracker : WorkerActivityTracker {
        var value: TrackedActiveWorkers? = null
        override suspend fun getTrackedActiveWorkers(): TrackedActiveWorkers? {
            val snapshot = value
            delay(50)
            return snapshot
        }

        override suspend fun setTrackedActiveWorkers(value: TrackedActiveWorkers?) {
            this.value = value
        }
    }
}
