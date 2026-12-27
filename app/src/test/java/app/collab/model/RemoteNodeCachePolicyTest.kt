package app.collab.model

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class RemoteNodeCachePolicyTest {
    private fun paired(
        origin: String = "http://192.168.1.20:7443",
        deviceId: String = "device-a",
        token: String = "token-a",
        nodeName: String = "Node A",
    ) = PairedNode(
        origin = origin,
        nodeName = nodeName,
        deviceId = deviceId,
        token = token,
        pairedAt = 1000,
    )

    @Test
    fun pairingToDifferentNodeClearsPreviousCaches() {
        val existing = paired()
        assertTrue(RemoteNodeCachePolicy.shouldClearOnPair(existing, paired(deviceId = "device-b")))
        assertTrue(
            RemoteNodeCachePolicy.shouldClearOnPair(
                existing,
                paired(origin = "http://192.168.1.21:7443"),
            ),
        )
    }

    @Test
    fun sameNodeUpdateKeepsCachesAndFirstPairDoesNotWipePreloadedState() {
        val existing = paired()
        assertFalse(RemoteNodeCachePolicy.shouldClearOnPair(existing, paired(nodeName = "Renamed")))
        assertFalse(RemoteNodeCachePolicy.shouldClearOnPair(existing, paired(token = "rotated")))
        assertFalse(RemoteNodeCachePolicy.shouldClearOnPair(null, paired()))
    }

    @Test
    fun onlyCurrentlyPairedNodeOwnsCacheWrites() {
        val current = paired()
        assertTrue(RemoteNodeCachePolicy.ownsCache(current, "http://192.168.1.20:7443", "device-a"))
        assertTrue(RemoteNodeCachePolicy.ownsCache(current, "  http://192.168.1.20:7443  ", "device-a"))
        assertFalse(RemoteNodeCachePolicy.ownsCache(current, "http://192.168.1.20:7443", "device-b"))
        assertFalse(RemoteNodeCachePolicy.ownsCache(current, "http://192.168.1.21:7443", "device-a"))
        assertFalse(RemoteNodeCachePolicy.ownsCache(null, "http://192.168.1.20:7443", "device-a"))
    }

    @Test
    fun unpairedStateExposesNoCachedRemoteData() {
        val cached = listOf("profile", "worker")
        assertEquals(emptyList<String>(), RemoteNodeCachePolicy.visible(null, cached))
        assertEquals(cached, RemoteNodeCachePolicy.visible(paired(), cached))
    }

    @Test
    fun ownerSwitchBetweenReadAndWriteRejectsTheOldNodeWrite() {
        val oldNode = paired(deviceId = "device-a")
        val newNode = paired(deviceId = "device-b")
        val oldIdentity = RemoteNodeCachePolicy.identity(oldNode)
        assertTrue(RemoteNodeCachePolicy.ownsCache(oldNode, oldIdentity.origin, oldIdentity.deviceId))
        assertFalse(RemoteNodeCachePolicy.ownsCache(newNode, oldIdentity.origin, oldIdentity.deviceId))
    }
}
