package app.collab.session

import app.collab.net.NodeRouter
import app.collab.net.NodeTransportException
import app.collab.testLanEndpoint
import app.collab.testRelayEndpoint
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class NetworkChangeHandlerTest {
    private val lan = testLanEndpoint("192.168.1.20", 7443)
    private val relay = testRelayEndpoint("relay.example.com", 7443)
    private var now = 1_000L

    @Test
    fun validatedNetworkResetsLanCooldownAndRefreshesOnce() = runTest {
        val router = NodeRouter(clock = { now }, lanCooldownMs = 60_000L)
        runCatching {
            router.run("node-1", listOf(lan, relay)) { endpoint ->
                if (endpoint.isLan) throw NodeTransportException("lan down")
                "relay"
            }
        }
        assertEquals(lan, lan)
        assertEquals(relay, router.lastGood("node-1"))
        assertEquals(now + 60_000L, router.state("node-1").lanCooldownUntil)

        var refreshes = 0
        val handler = NetworkChangeHandler(this, router) { refreshes++ }
        handler.onValidatedNetworkAvailable()
        advanceUntilIdle()

        assertEquals(0L, router.state("node-1").lanCooldownUntil)
        assertEquals(1, refreshes)
        assertEquals(relay, router.lastGood("node-1"))
        assertEquals(listOf(lan, relay), router.orderedCandidates("node-1", listOf(lan, relay)))
    }

    @Test
    fun reentrantCallbacksWhileRefreshIsRunningDoNotStackRefreshes() = runTest {
        val router = NodeRouter(clock = { now }, lanCooldownMs = 60_000L)
        val gate = CompletableDeferred<Unit>()
        var refreshes = 0
        val handler = NetworkChangeHandler(this, router) {
            refreshes++
            gate.await()
        }

        handler.onValidatedNetworkAvailable()
        advanceUntilIdle()
        handler.onValidatedNetworkAvailable()
        advanceUntilIdle()
        assertEquals(1, refreshes)

        gate.complete(Unit)
        advanceUntilIdle()
        handler.onValidatedNetworkAvailable()
        advanceUntilIdle()
        assertEquals(2, refreshes)
        assertTrue(router.state("node-1").lanCooldownUntil == 0L)
    }
}
