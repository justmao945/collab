package app.collab.model

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class RemoteNodeCachePolicyTest {
    private val key = "AQEBAQEBAQEBAQEBAQEBAQEBAQEBAQEBAQEBAQEBAQE="

    private fun paired(
        nodeId: String = "node-a",
        nodeName: String = "Node A",
        deviceId: String = "device-a",
        token: String = "token-a",
        endpoints: List<NodeEndpoint> = listOf(NodeEndpoint("lan", "ws://192.168.1.20:7443")),
    ) = PairedNode(
        nodeId = nodeId,
        nodeName = nodeName,
        key = key,
        endpoints = endpoints,
        deviceId = deviceId,
        token = token,
        pairedAt = 1000,
    )

    @Test
    fun differentNodeIdOrDeviceClearsCachesWhileEndpointAndNameUpdatesKeepThem() {
        val existing = paired()
        assertTrue(RemoteNodeCachePolicy.shouldClearOnPair(existing, paired(nodeId = "node-b")))
        assertTrue(RemoteNodeCachePolicy.shouldClearOnPair(existing, paired(deviceId = "device-b")))
        assertFalse(
            RemoteNodeCachePolicy.shouldClearOnPair(
                existing,
                paired(endpoints = listOf(NodeEndpoint("relay", "ws://relay.example.com:7443"))),
            ),
        )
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
        assertTrue(
            RemoteNodeCachePolicy.ownsCache(
                current.copy(endpoints = listOf(NodeEndpoint("lan", "ws://10.0.0.9:7443"))),
                "node-a",
                "device-a",
            ),
        )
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
            RemoteNodeCachePolicy.identity(
                paired(
                    token = "new-token",
                    endpoints = listOf(NodeEndpoint("lan", "ws://10.0.0.2:7443")),
                ),
            ),
        )
    }

    @Test
    fun endpointPriorityPutsLanBeforeRelay() {
        val relay = NodeEndpoint("relay", "ws://relay.example.com:7443")
        val lan = NodeEndpoint("lan", "ws://192.168.1.20:7443")
        assertEquals(listOf(lan, relay), prioritizeEndpoints(listOf(relay, lan)))
    }
}
