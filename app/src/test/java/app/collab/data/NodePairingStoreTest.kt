package app.collab.data

import app.collab.TEST_CHANNEL_KEY
import app.collab.model.NodeEndpoint
import app.collab.model.PairedNode
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class NodePairingStoreTest {
    private class InMemoryPairingStore : PairingStore {
        private val byNode = LinkedHashMap<String, PairedNode>()

        override suspend fun listPaired(): List<PairedNode> = byNode.values.toList()

        override suspend fun getPaired(nodeId: String): PairedNode? = byNode[nodeId.trim()]

        override suspend fun savePaired(node: PairedNode) {
            byNode[node.nodeId] = node
        }

        override suspend fun removePaired(nodeId: String) {
            byNode.remove(nodeId.trim())
        }
    }

    private fun node(nodeId: String, deviceId: String = "device-1"): PairedNode = PairedNode(
        nodeId = nodeId,
        nodeName = "Node $nodeId",
        key = TEST_CHANNEL_KEY,
        endpoints = listOf(
            NodeEndpoint(NodeEndpoint.TYPE_LAN, "ws://192.168.1.20:7443"),
            NodeEndpoint(NodeEndpoint.TYPE_RELAY, "ws://relay.example.com:7443"),
        ),
        deviceId = deviceId,
        token = "token-$nodeId",
        pairedAt = 100L,
    )

    @Test
    fun inMemoryMultiNodeStoreKeepsNodesIndependent() = runTest {
        val store = InMemoryPairingStore()
        val first = node("node-1")
        val second = node("node-2")
        store.savePaired(first)
        store.savePaired(second)
        assertEquals(listOf(first, second), store.listPaired())
        assertEquals(first, store.getPaired("node-1"))
        assertEquals(second, store.getPaired(" node-2 "))

        val updated = first.copy(nodeName = "Renamed", endpoints = first.endpoints.reversed())
        store.savePaired(updated)
        assertEquals(updated, store.getPaired("node-1"))
        assertEquals(second, store.getPaired("node-2"))

        store.removePaired("node-1")
        assertNull(store.getPaired("node-1"))
        assertEquals(listOf(second), store.listPaired())
    }

    @Test
    fun pairedNodesJsonRoundTripsListAndIgnoresCorruptLegacyData() {
        val nodes = listOf(node("node-1"), node("node-2", deviceId = "device-2"))
        val encoded = PairedNodesJson.encode(nodes)
        assertEquals(nodes, PairedNodesJson.decode(encoded))
        assertTrue(PairedNodesJson.decode("not json").isEmpty())
        assertTrue(PairedNodesJson.decode("""{"v":1,"nodeId":"old"}""").isEmpty())
        assertTrue(PairedNodesJson.decode("[]").isEmpty())
    }
}
