package app.collab.model

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class RemoteNodeCachePolicyTest {
    private fun paired(
        nodeId: String = "node-a",
        origin: String = "http://192.168.1.20:7443",
        deviceId: String = "device-a",
        token: String = "token-a",
        nodeName: String = "Node A",
    ) = PairedNode(
        nodeId = nodeId,
        origin = origin,
        nodeName = nodeName,
        deviceId = deviceId,
        token = token,
        pairedAt = 1000,
    )

    @Test
    fun differentNodeIdOrDeviceClearsCachesWhileOriginAndNameUpdatesKeepThem() {
        val existing = paired()
        assertTrue(RemoteNodeCachePolicy.shouldClearOnPair(existing, paired(nodeId = "node-b")))
        assertTrue(RemoteNodeCachePolicy.shouldClearOnPair(existing, paired(deviceId = "device-b")))
        assertFalse(RemoteNodeCachePolicy.shouldClearOnPair(existing, paired(origin = "http://192.168.1.21:7443")))
        assertFalse(RemoteNodeCachePolicy.shouldClearOnPair(existing, paired(nodeName = "Renamed")))
        assertFalse(RemoteNodeCachePolicy.shouldClearOnPair(existing, paired(token = "rotated")))
        assertFalse(RemoteNodeCachePolicy.shouldClearOnPair(null, paired()))
    }

    @Test
    fun onlyCurrentNodeIdAndDeviceOwnTheCache() {
        val current = paired()
        assertTrue(RemoteNodeCachePolicy.ownsCache(current, "node-a", "device-a"))
        assertTrue(RemoteNodeCachePolicy.ownsCache(current, "  node-a  ", "device-a"))
        assertFalse(RemoteNodeCachePolicy.ownsCache(current, "node-a", "device-b"))
        assertFalse(RemoteNodeCachePolicy.ownsCache(current, "node-b", "device-a"))
        assertTrue(RemoteNodeCachePolicy.ownsCache(current.copy(origin = "http://10.0.0.9:7443"), "node-a", "device-a"))
        assertFalse(RemoteNodeCachePolicy.ownsCache(null, "node-a", "device-a"))
        assertFalse(RemoteNodeCachePolicy.ownsCache(paired(nodeId = ""), "", "device-a"))
    }

    @Test
    fun unpairedOrLegacyBlankNodeIdExposesNoCachedRemoteData() {
        val cached = listOf("agent", "project")
        assertEquals(emptyList<String>(), RemoteNodeCachePolicy.visible(null, cached))
        assertEquals(emptyList<String>(), RemoteNodeCachePolicy.visible(paired(nodeId = ""), cached))
        assertEquals(cached, RemoteNodeCachePolicy.visible(paired(), cached))
    }

    @Test
    fun identityIsNodeIdAndDeviceIdOnly() {
        assertEquals(NodeIdentity("node-a", "device-a"), RemoteNodeCachePolicy.identity(paired()))
        assertEquals(
            RemoteNodeCachePolicy.identity(paired()),
            RemoteNodeCachePolicy.identity(paired(origin = "http://10.0.0.2:7443", token = "new-token")),
        )
    }
}
