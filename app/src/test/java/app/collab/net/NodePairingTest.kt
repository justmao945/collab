package app.collab.net

import app.collab.FakeNodeGateway
import app.collab.TEST_CHANNEL_KEY
import app.collab.data.PairingStore
import app.collab.model.NodeConnection
import app.collab.model.NodeEndpoint
import app.collab.model.NodeInfo
import app.collab.model.PairedNode
import app.collab.testLanEndpoint
import app.collab.testPairedNode
import app.collab.testRelayEndpoint
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class NodePairingTest {
    private class FakePairingStore(initial: List<PairedNode> = emptyList()) : PairingStore {
        val nodes = initial.toMutableList()
        val saved = mutableListOf<PairedNode>()
        val removed = mutableListOf<String>()
        override suspend fun listPaired(): List<PairedNode> = nodes.toList()
        override suspend fun getPaired(nodeId: String): PairedNode? = nodes.firstOrNull { it.nodeId == nodeId }
        override suspend fun savePaired(node: PairedNode) {
            saved += node
            nodes.removeAll { it.nodeId == node.nodeId }
            nodes += node
        }
        override suspend fun removePaired(nodeId: String) {
            removed += nodeId
            nodes.removeAll { it.nodeId == nodeId }
        }
    }

    private val existing = testPairedNode(
        nodeId = "node-1",
        nodeName = "Old Node",
        deviceId = "device-a",
        token = "token-a",
        pairedAt = 100,
        endpoints = listOf(testLanEndpoint("192.168.1.10"), testRelayEndpoint()),
    )

    private val other = testPairedNode(
        nodeId = "node-other",
        nodeName = "Other",
        deviceId = "device-o",
        token = "token-o",
        pairedAt = 50,
        endpoints = listOf(testLanEndpoint("192.168.1.30")),
    )

    private fun qr(
        nodeId: String = "node-1",
        name: String = "Scanned Node",
        key: String = TEST_CHANNEL_KEY,
        endpoints: String = """[{"type":"lan","url":"ws://192.168.1.20:7443"}]""",
        code: String = "fresh",
    ) = """{"v":2,"nodeId":"$nodeId","name":"$name","key":"$key","endpoints":$endpoints,"code":"$code"}"""

    @Test
    fun sameNodeGetNodeSuccessUpdatesNameMergesEndpointsAndKeepsCredentials() = runTest {
        val gateway = FakeNodeGateway()
        gateway.nodeInfo = NodeInfo("node-1", "Renamed Node", "0.2.0", "2026-01-01T00:00:00Z")
        gateway.pairHandler = { _, _, _ -> error("must not POST /v1/pair for a valid existing device") }
        val store = FakePairingStore(listOf(existing, other))
        val scannedEndpoints = listOf(testLanEndpoint("192.168.1.20"), testRelayEndpoint())
        val paired = NodePairing(gateway, store, { "Pixel" }, { 999 }).pair(
            qr(
                endpoints = """[{"type":"lan","url":"ws://192.168.1.20:7443"},""" +
                    """{"type":"relay","url":"ws://relay.example.com:7443"}]""",
            ),
        )

        assertEquals("Renamed Node", paired.nodeName)
        assertEquals(existing.key, paired.key)
        assertEquals("device-a", paired.deviceId)
        assertEquals("token-a", paired.token)
        assertEquals(100, paired.pairedAt)
        // Union: old LAN, new LAN, relay; LAN before relay.
        assertEquals(
            listOf(
                testLanEndpoint("192.168.1.10"),
                scannedEndpoints[0],
                scannedEndpoints[1],
            ),
            paired.endpoints,
        )
        assertEquals(1, store.saved.size)
        assertEquals(2, store.nodes.size)
        assertEquals(other, store.nodes.first { it.nodeId == "node-other" })
        assertTrue(gateway.calls.single().startsWith("getNode:node-1:ws://192.168.1.20:7443"))
    }

    @Test
    fun sameNodeUnauthorizedFallsThroughToFreshPairUsingScannedKey() = runTest {
        val gateway = FakeNodeGateway()
        gateway.getNodeHandler = { throw NodeException(401, "invalid_token", "revoked") }
        gateway.pairHandler = { qrPayload, endpoint, _ ->
            NodeConnection(
                nodeId = qrPayload.nodeId,
                nodeName = "Paired Again",
                deviceId = "device-b",
                token = "token-b",
                key = qrPayload.key,
                endpoint = endpoint,
            )
        }
        val store = FakePairingStore(listOf(existing, other))
        val paired = NodePairing(gateway, store, { "Pixel" }, { 999 }).pair(qr())

        assertEquals("device-b", paired.deviceId)
        assertEquals("token-b", paired.token)
        assertEquals("Paired Again", paired.nodeName)
        assertEquals(999, paired.pairedAt)
        assertEquals(TEST_CHANNEL_KEY, paired.key)
        assertEquals(listOf(testLanEndpoint("192.168.1.20")), paired.endpoints)
        assertEquals(2, store.nodes.size)
        assertEquals(1, store.nodes.count { it.nodeId == "node-1" })
        assertEquals(
            listOf(
                "getNode:node-1:ws://192.168.1.20:7443",
                "pair:node-1:ws://192.168.1.20:7443:Pixel",
            ),
            gateway.calls,
        )
    }

    @Test
    fun sameNodeChannelAuthCodeFallsThroughToFreshPair() = runTest {
        val gateway = FakeNodeGateway()
        gateway.getNodeHandler = { throw NodeException(0, "channel_auth", "channel auth") }
        var pairedFresh = false
        gateway.pairHandler = { qrPayload, endpoint, _ ->
            pairedFresh = true
            NodeConnection(qrPayload.nodeId, "Node", "device-b", "token-b", qrPayload.key, endpoint)
        }
        val store = FakePairingStore(listOf(existing))
        NodePairing(gateway, store, { "Pixel" }, { 999 }).pair(qr())
        assertTrue(pairedFresh)
    }

    @Test
    fun sameNodeForbiddenDoesNotFallThroughOrOverwrite() = runTest {
        val gateway = FakeNodeGateway()
        gateway.getNodeHandler = { throw NodeException(403, "forbidden", "forbidden") }
        gateway.pairHandler = { _, _, _ -> error("must not pair on 403") }
        val store = FakePairingStore(listOf(existing))
        val error = runCatching { NodePairing(gateway, store, { "Pixel" }, { 999 }).pair(qr()) }.exceptionOrNull()
        assertEquals(403, (error as NodeException).status)
        assertEquals(existing, store.nodes.single())
        assertTrue(store.saved.isEmpty())
    }

    @Test
    fun sameNodeTransportFailureNeverOverwritesExistingOrPairs() = runTest {
        val gateway = FakeNodeGateway()
        gateway.getNodeHandler = { throw NodeTransportException("offline") }
        gateway.pairHandler = { _, _, _ -> error("must not pair on transport failure") }
        val store = FakePairingStore(listOf(existing))
        val single = qr(endpoints = """[{"type":"lan","url":"ws://192.168.1.10:7443"}]""")
        val error = runCatching { NodePairing(gateway, store, { "Pixel" }, { 999 }).pair(single) }.exceptionOrNull()
        assertTrue(error is NodeTransportException)
        assertEquals(existing, store.nodes.single())
        assertEquals(emptyList<PairedNode>(), store.saved)
    }

    @Test
    fun sameNodeNotFoundOrMismatchNeverOverwritesOrFallsThrough() = runTest {
        val gateway = FakeNodeGateway()
        gateway.getNodeHandler = { throw NodeException(404, "not_found", "no node endpoint") }
        gateway.pairHandler = { _, _, _ -> error("must not pair on 404") }
        val store = FakePairingStore(listOf(existing))
        val notFound = runCatching {
            NodePairing(gateway, store, { "Pixel" }, { 999 }).pair(
                qr(endpoints = """[{"type":"lan","url":"ws://192.168.1.10:7443"}]"""),
            )
        }.exceptionOrNull()
        assertEquals(404, (notFound as NodeException).status)
        assertEquals(existing, store.nodes.single())

        gateway.getNodeHandler = { NodeInfo(nodeId = "node-other", nodeName = "Wrong") }
        val mismatch = runCatching {
            NodePairing(gateway, store, { "Pixel" }, { 999 }).pair(
                qr(endpoints = """[{"type":"lan","url":"ws://192.168.1.10:7443"}]"""),
            )
        }.exceptionOrNull()
        assertEquals("node_identity_mismatch", (mismatch as NodeException).code)
        assertEquals(existing, store.nodes.single())
        assertTrue(store.saved.isEmpty())
    }

    @Test
    fun differentNodePairsAndSavesAlongsideExistingNodeAndFallsBackToRelay() = runTest {
        val gateway = FakeNodeGateway()
        gateway.pairHandler = { qrPayload, endpoint, _ ->
            if (endpoint.type == NodeEndpoint.TYPE_LAN) throw NodeTransportException("lan down")
            NodeConnection(
                nodeId = qrPayload.nodeId,
                nodeName = qrPayload.name,
                deviceId = "device-new",
                token = "token-new",
                key = qrPayload.key,
                endpoint = endpoint,
            )
        }
        val store = FakePairingStore(listOf(existing))
        val paired = NodePairing(gateway, store, { "Pixel" }, { 999 }).pair(
            qr(
                nodeId = "node-2",
                endpoints = """[{"type":"lan","url":"ws://192.168.1.20:7443"},""" +
                    """{"type":"relay","url":"ws://relay.example.com:7443"}]""",
            ),
        )
        assertEquals("node-2", paired.nodeId)
        assertEquals(listOf(testLanEndpoint("192.168.1.20"), testRelayEndpoint()), paired.endpoints)
        assertEquals(2, store.nodes.size)
        assertEquals(existing, store.nodes.first { it.nodeId == "node-1" })
        assertEquals(
            listOf(
                "pair:node-2:ws://192.168.1.20:7443:Pixel",
                "pair:node-2:ws://relay.example.com:7443:Pixel",
            ),
            gateway.calls,
        )
    }

    @Test
    fun pairResponseIdentityMismatchIsRejectedWithoutSaving() = runTest {
        val gateway = FakeNodeGateway()
        gateway.pairHandler = { _, endpoint, _ ->
            NodeConnection("node-other", "Other", "d", "t", TEST_CHANNEL_KEY, endpoint)
        }
        val store = FakePairingStore()
        val error = runCatching { NodePairing(gateway, store, { "Pixel" }, { 999 }).pair(qr()) }.exceptionOrNull()
        assertEquals("node_identity_mismatch", (error as NodeException).code)
        assertTrue(store.nodes.isEmpty())
        assertTrue(store.saved.isEmpty())
    }

    @Test
    fun malformedOrLegacyQrIsRejectedBeforeAnyNetworkCall() = runTest {
        val gateway = FakeNodeGateway()
        val store = FakePairingStore(listOf(existing))
        assertThrows(QrFormatException::class.java) {
            kotlinx.coroutines.runBlocking {
                NodePairing(gateway, store, { "Pixel" }, { 999 }).pair(
                    """{"v":1,"nodeId":"node-1","origin":"http://192.168.1.20:7443","code":"c","name":"n"}""",
                )
            }
        }
        assertTrue(gateway.calls.isEmpty())
        assertEquals(existing, store.nodes.single())
    }

    @Test
    fun unpairOnlyRemovesRequestedNodeAndUnpairAllRemovesEveryNode() = runTest {
        val gateway = FakeNodeGateway()
        val store = FakePairingStore(listOf(existing, other))
        val pairing = NodePairing(gateway, store, { "Pixel" }, { 999 })
        pairing.unpair("node-1")
        assertEquals(listOf("node-other"), store.nodes.map { it.nodeId })
        assertEquals(listOf("node-1"), store.removed)
        pairing.unpairAll()
        assertTrue(store.nodes.isEmpty())
        assertTrue(gateway.calls.isEmpty())
    }

    @Test
    fun mergeEndpointsDeduplicatesAndOrdersLanBeforeRelay() {
        val relay = testRelayEndpoint()
        val lanA = testLanEndpoint("192.168.1.10")
        val lanB = testLanEndpoint("192.168.1.20")
        assertEquals(
            listOf(lanA, lanB, relay),
            NodePairing.mergeEndpoints(listOf(relay, lanA), listOf(lanA, lanB, relay)),
        )
    }
}
