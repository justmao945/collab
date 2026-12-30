package app.collab.net

import app.collab.testLanEndpoint
import app.collab.testRelayEndpoint
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class NodeRouterTest {
    private val lan = testLanEndpoint("192.168.1.20", 7443)
    private val relay = testRelayEndpoint("relay.example.com", 7443)
    private var now = 1_000L
    private val router = NodeRouter(clock = { now }, lanCooldownMs = 60_000L)

    @Test
    fun orderedCandidatesAlwaysPutLanBeforeRelay() {
        assertEquals(listOf(lan, relay), router.orderedCandidates("node-1", listOf(relay, lan)))
        assertEquals(relay, router.preferredEndpoint("node-1", listOf(relay)))
        assertEquals(lan, router.preferredEndpoint("node-1", listOf(lan, relay)))
        assertNull(router.preferredEndpoint("node-1", emptyList()))
    }

    @Test
    fun lanTransportFailureSwitchesToRelayAndCoolsDownLanForSixtySeconds() = runTest {
        val attempted = mutableListOf<String>()
        val result = router.run("node-1", listOf(lan, relay)) { endpoint ->
            attempted += endpoint.type
            if (endpoint.type == "lan") throw NodeTransportException("lan down")
            "relay-result"
        }
        assertEquals("relay-result", result)
        assertEquals(listOf("lan", "relay"), attempted)
        assertEquals(relay, router.lastGood("node-1"))
        assertEquals(now + 60_000L, router.state("node-1").lanCooldownUntil)
        assertEquals(listOf(relay), router.orderedCandidates("node-1", listOf(lan, relay)))

        // During cooldown: go straight to relay.
        attempted.clear()
        now += 59_999L
        assertEquals(
            "relay-again",
            router.run("node-1", listOf(lan, relay)) { endpoint ->
                attempted += endpoint.type
                "relay-again"
            },
        )
        assertEquals(listOf("relay"), attempted)

        // After the cooldown: try LAN once, fail, then relay again.
        attempted.clear()
        now += 1L
        assertEquals(
            "relay-after-cooldown",
            router.run("node-1", listOf(lan, relay)) { endpoint ->
                attempted += endpoint.type
                if (endpoint.type == "lan") throw NodeTransportException("lan still down")
                "relay-after-cooldown"
            },
        )
        assertEquals(listOf("lan", "relay"), attempted)
        assertEquals(now + 60_000L, router.state("node-1").lanCooldownUntil)
    }

    @Test
    fun lanSuccessAfterCooldownClearsCooldownAndRemembersLan() = runTest {
        val first = runCatching {
            router.run("node-1", listOf(lan, relay)) { endpoint ->
                throw NodeTransportException("lan down")
            }
        }
        assertTrue(first.exceptionOrNull() is NodeTransportException)
        now += 60_000L
        val endpoint = router.run("node-1", listOf(lan, relay)) { it }
        assertEquals(lan, endpoint)
        assertEquals(lan, router.lastGood("node-1"))
        assertEquals(0L, router.state("node-1").lanCooldownUntil)
        assertEquals(listOf(lan, relay), router.orderedCandidates("node-1", listOf(lan, relay)))
    }

    @Test
    fun nodeExceptionDoesNotFallBackAndDoesNotSetCooldown() = runTest {
        val attempted = mutableListOf<String>()
        val error = runCatching {
            router.run("node-1", listOf(lan, relay)) { endpoint ->
                attempted += endpoint.type
                throw NodeException(401, "channel_auth", "bad key")
            }
        }.exceptionOrNull()
        assertEquals(401, (error as NodeException).status)
        assertEquals(listOf("lan"), attempted)
        assertEquals(0L, router.state("node-1").lanCooldownUntil)
        assertEquals(listOf(lan, relay), router.orderedCandidates("node-1", listOf(lan, relay)))
    }

    @Test
    fun singleEndpointNodesHaveNoFallbackOrCooldown() = runTest {
        val lanAttempts = mutableListOf<String>()
        val error = runCatching {
            router.run("node-lan", listOf(lan)) { endpoint ->
                lanAttempts += endpoint.type
                throw NodeTransportException("lan down")
            }
        }.exceptionOrNull()
        assertTrue(error is NodeTransportException)
        assertEquals(listOf("lan"), lanAttempts)
        assertEquals(0L, router.state("node-lan").lanCooldownUntil)
        assertEquals(listOf(lan), router.orderedCandidates("node-lan", listOf(lan)))

        val relayAttempts = mutableListOf<String>()
        assertEquals(
            "ok",
            router.run("node-relay", listOf(relay)) { endpoint ->
                relayAttempts += endpoint.type
                "ok"
            },
        )
        assertEquals(listOf("relay"), relayAttempts)
        assertEquals(relay, router.lastGood("node-relay"))
    }

    @Test
    fun stateIsPerNodeAndResetClearsRouteMemory() = runTest {
        router.run("node-1", listOf(lan, relay)) { "ok" }
        assertEquals(lan, router.lastGood("node-1"))
        assertNull(router.lastGood("node-2"))
        router.reset("node-1")
        assertNull(router.lastGood("node-1"))
        assertTrue(router.state("node-1").lanCooldownUntil == 0L)
    }
}
