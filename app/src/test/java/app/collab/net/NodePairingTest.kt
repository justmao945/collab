package app.collab.net

import app.collab.FakeNodeGateway
import app.collab.data.PairingStore
import app.collab.model.NodeInfo
import app.collab.model.PairedNode
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class NodePairingTest {
    private class FakePairingStore(initial: PairedNode?) : PairingStore {
        var paired: PairedNode? = initial
        val saved = mutableListOf<PairedNode>()
        var cleared = 0
        override suspend fun getPaired(): PairedNode? = paired
        override suspend fun savePaired(node: PairedNode) {
            saved += node
            paired = node
        }
        override suspend fun clearPaired() {
            cleared++
            paired = null
        }
    }

    private val existing = PairedNode(
        nodeId = "node-1",
        origin = "http://192.168.1.10:7443",
        nodeName = "Old Node",
        deviceId = "device-a",
        token = "token-a",
        pairedAt = 100,
    )

    private fun qr(
        nodeId: String = "node-1",
        origin: String = "http://192.168.1.20:7443",
        code: String = "fresh",
        name: String = "Scanned Node",
    ) = """{"v":1,"nodeId":"$nodeId","origin":"$origin","code":"$code","name":"$name"}"""

    @Test
    fun sameNodeGetNodeSuccessUpdatesOriginAndNameWithoutPairingOrRotatingToken() = runTest {
        val gateway = FakeNodeGateway()
        gateway.nodeInfo = NodeInfo("node-1", "Renamed Node", "0.2.0", "2026-01-01T00:00:00Z")
        gateway.pairHandler = { _, _ -> error("must not POST /v1/pair for a valid existing device") }
        val store = FakePairingStore(existing)
        val paired = NodePairing(gateway, store, { "Pixel" }, { 999 }).pair(qr())

        assertEquals("Renamed Node", paired.nodeName)
        assertEquals("http://192.168.1.20:7443", paired.origin)
        assertEquals("device-a", paired.deviceId)
        assertEquals("token-a", paired.token)
        assertEquals(100, paired.pairedAt)
        assertEquals(1, store.saved.size)
        assertTrue(gateway.calls.single().startsWith("getNode:node-1:http://192.168.1.20:7443"))
    }

    @Test
    fun sameNodeUnauthorizedFallsThroughToPairWithFreshCode() = runTest {
        val gateway = FakeNodeGateway()
        gateway.getNodeHandler = { throw NodeException(401, "invalid_token", "revoked") }
        gateway.pairHandler = { qrPayload, _ ->
            NodeConnection(
                nodeId = qrPayload.nodeId,
                origin = qrPayload.origin,
                nodeName = "Paired Again",
                deviceId = "device-b",
                token = "token-b",
            )
        }
        val store = FakePairingStore(existing)
        val paired = NodePairing(gateway, store, { "Pixel" }, { 999 }).pair(qr())

        assertEquals("device-b", paired.deviceId)
        assertEquals("token-b", paired.token)
        assertEquals("Paired Again", paired.nodeName)
        assertEquals(999, paired.pairedAt)
        assertEquals(listOf("getNode:node-1:http://192.168.1.20:7443", "pair:node-1:http://192.168.1.20:7443:Pixel"), gateway.calls)
    }

    @Test
    fun sameNodeForbiddenAlsoFallsThroughToFreshPair() = runTest {
        val gateway = FakeNodeGateway()
        gateway.getNodeHandler = { throw NodeException(403, "forbidden", "forbidden") }
        gateway.pairHandler = { qrPayload, _ ->
            NodeConnection(qrPayload.nodeId, qrPayload.origin, "Node", "device-b", "token-b")
        }
        val store = FakePairingStore(existing)
        NodePairing(gateway, store, { "Pixel" }, { 999 }).pair(qr())
        assertTrue(gateway.calls.any { it.startsWith("pair:") })
    }

    @Test
    fun sameNodeTransportFailureNeverOverwritesExistingPairingOrPairs() = runTest {
        val gateway = FakeNodeGateway()
        gateway.getNodeHandler = { throw NodeTransportException("offline") }
        gateway.pairHandler = { _, _ -> error("must not pair on transport failure") }
        val store = FakePairingStore(existing)
        val error = runCatching { NodePairing(gateway, store, { "Pixel" }, { 999 }).pair(qr()) }.exceptionOrNull()
        assertTrue(error is NodeTransportException)
        assertEquals(existing, store.paired)
        assertEquals(emptyList<PairedNode>(), store.saved)
    }

    @Test
    fun sameNodeNotFoundOrMismatchNeverOverwritesOrFallsThrough() = runTest {
        val gateway = FakeNodeGateway()
        gateway.getNodeHandler = { throw NodeException(404, "not_found", "no node endpoint") }
        gateway.pairHandler = { _, _ -> error("must not pair on 404") }
        val store = FakePairingStore(existing)
        val notFound = runCatching { NodePairing(gateway, store, { "Pixel" }, { 999 }).pair(qr()) }.exceptionOrNull()
        assertEquals(404, (notFound as NodeException).status)
        assertEquals(existing, store.paired)

        gateway.getNodeHandler = { NodeInfo(nodeId = "node-other", nodeName = "Wrong") }
        val mismatch = runCatching { NodePairing(gateway, store, { "Pixel" }, { 999 }).pair(qr()) }.exceptionOrNull()
        assertEquals("node_identity_mismatch", (mismatch as NodeException).code)
        assertEquals(existing, store.paired)
        assertTrue(store.saved.isEmpty())
    }

    @Test
    fun differentNodePairsAndSavesNewNodeId() = runTest {
        val gateway = FakeNodeGateway()
        gateway.getNodeHandler = { error("must not GET existing device against a different node") }
        gateway.pairHandler = { qrPayload, device ->
            NodeConnection(
                nodeId = qrPayload.nodeId,
                origin = qrPayload.origin,
                nodeName = qrPayload.name,
                deviceId = "device-new",
                token = "token-new",
            )
        }
        val store = FakePairingStore(existing)
        val paired = NodePairing(gateway, store, { "Pixel" }, { 999 }).pair(qr(nodeId = "node-2"))
        assertEquals("node-2", paired.nodeId)
        assertEquals("node-2", store.paired?.nodeId)
        assertEquals(1, store.saved.size)
        assertTrue(gateway.calls.single().startsWith("pair:node-2:"))
    }

    @Test
    fun pairResponseIdentityMismatchIsRejectedWithoutSaving() = runTest {
        val gateway = FakeNodeGateway()
        gateway.pairHandler = { _, _ ->
            NodeConnection("node-other", "http://192.168.1.20:7443", "Other", "d", "t")
        }
        val store = FakePairingStore(null)
        val error = runCatching { NodePairing(gateway, store, { "Pixel" }, { 999 }).pair(qr()) }.exceptionOrNull()
        assertEquals("node_identity_mismatch", (error as NodeException).code)
        assertEquals(null, store.paired)
        assertTrue(store.saved.isEmpty())
    }

    @Test
    fun malformedOrLegacyQrIsRejectedBeforeAnyNetworkCall() = runTest {
        val gateway = FakeNodeGateway()
        val store = FakePairingStore(existing)
        assertThrows(QrFormatException::class.java) {
            kotlinx.coroutines.runBlocking {
                NodePairing(gateway, store, { "Pixel" }, { 999 }).pair(
                    """{"v":1,"origin":"http://192.168.1.20:7443","code":"c","name":"n"}""",
                )
            }
        }
        assertTrue(gateway.calls.isEmpty())
        assertEquals(existing, store.paired)
    }

    @Test
    fun unpairOnlyClearsLocalCredentials() = runTest {
        val gateway = FakeNodeGateway()
        val store = FakePairingStore(existing)
        NodePairing(gateway, store, { "Pixel" }, { 999 }).unpair()
        assertEquals(null, store.paired)
        assertEquals(1, store.cleared)
        assertTrue(gateway.calls.isEmpty())
    }
}
