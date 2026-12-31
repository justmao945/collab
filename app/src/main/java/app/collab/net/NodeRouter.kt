package app.collab.net

import app.collab.model.NodeEndpoint
import app.collab.model.PairedNode
import app.collab.model.prioritizeEndpoints
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

data class NodeRouteState(
    val lastGood: NodeEndpoint? = null,
    val lanCooldownUntil: Long = 0L,
)

/**
 * Per-node ordered endpoint routing. LAN is preferred; a LAN transport failure switches to relay
 * immediately and puts LAN in a 60 s cooldown. After the cooldown the next attempt tries LAN once
 * again before falling back. Single-endpoint nodes have no fallback or cooldown.
 */
class NodeRouter(
    private val clock: () -> Long = System::currentTimeMillis,
    private val lanCooldownMs: Long = LAN_COOLDOWN_MS,
) {
    private val lock = Any()
    private val states = HashMap<String, NodeRouteState>()
    private val _lastGoodEndpoints = MutableStateFlow<Map<String, NodeEndpoint>>(emptyMap())
    val lastGoodEndpoints: StateFlow<Map<String, NodeEndpoint>> = _lastGoodEndpoints.asStateFlow()

    fun state(nodeId: String): NodeRouteState = synchronized(lock) {
        states[nodeId.trim()] ?: NodeRouteState()
    }

    fun lastGood(nodeId: String): NodeEndpoint? = state(nodeId).lastGood

    fun reset(nodeId: String) {
        val key = nodeId.trim()
        synchronized(lock) {
            states.remove(key)
            if (_lastGoodEndpoints.value.containsKey(key)) {
                _lastGoodEndpoints.value = _lastGoodEndpoints.value - key
            }
        }
    }

    fun resetAll() {
        synchronized(lock) {
            states.clear()
            _lastGoodEndpoints.value = emptyMap()
        }
    }

    /** A validated network change clears every node's LAN cooldown (last-good path is kept). */
    fun clearLanCooldowns() {
        synchronized(lock) {
            for ((key, current) in states) {
                if (current.lanCooldownUntil != 0L) {
                    states[key] = current.copy(lanCooldownUntil = 0L)
                }
            }
        }
    }

    fun preferredEndpoint(nodeId: String, endpoints: List<NodeEndpoint>): NodeEndpoint? =
        orderedCandidates(nodeId, endpoints).firstOrNull()

    /** LAN endpoints first; during LAN cooldown only relay endpoints are candidates. */
    fun orderedCandidates(nodeId: String, endpoints: List<NodeEndpoint>): List<NodeEndpoint> {
        val prioritized = prioritizeEndpoints(endpoints)
        if (prioritized.isEmpty()) return emptyList()
        val hasLan = prioritized.any { it.isLan }
        val hasRelay = prioritized.any { it.isRelay }
        if (!hasLan || !hasRelay) return prioritized
        val cooldownUntil = synchronized(lock) {
            states[nodeId.trim()]?.lanCooldownUntil ?: 0L
        }
        return if (clock() < cooldownUntil) {
            prioritized.filterNot { it.isLan }
        } else {
            prioritized
        }
    }

    fun markSuccess(nodeId: String, endpoint: NodeEndpoint) {
        val key = nodeId.trim()
        synchronized(lock) {
            val current = states[key] ?: NodeRouteState()
            states[key] = current.copy(
                lastGood = endpoint,
                lanCooldownUntil = if (endpoint.isLan) 0L else current.lanCooldownUntil,
            )
            if (current.lastGood != endpoint) {
                _lastGoodEndpoints.value = _lastGoodEndpoints.value + (key to endpoint)
            }
        }
    }

    fun markTransportFailure(nodeId: String, endpoint: NodeEndpoint, hasFallback: Boolean) {
        if (!endpoint.isLan || !hasFallback) return
        val key = nodeId.trim()
        synchronized(lock) {
            val current = states[key] ?: NodeRouteState()
            states[key] = current.copy(lanCooldownUntil = clock() + lanCooldownMs)
        }
    }

    suspend fun <T> run(
        nodeId: String,
        endpoints: List<NodeEndpoint>,
        attempt: suspend (NodeEndpoint) -> T,
    ): T {
        val prioritized = prioritizeEndpoints(endpoints)
        require(prioritized.isNotEmpty()) { "Agent Node has no endpoints." }
        val key = nodeId.trim()
        val hasLan = prioritized.any { it.isLan }
        val hasRelay = prioritized.any { it.isRelay }
        val hasFallback = hasLan && hasRelay
        val cooldownUntil = synchronized(lock) { states[key]?.lanCooldownUntil ?: 0L }
        val inCooldown = hasFallback && clock() < cooldownUntil
        var lastError: NodeTransportException? = null
        if (hasFallback) {
            if (!inCooldown) {
                for (endpoint in prioritized.filter { it.isLan }) {
                    try {
                        val result = attempt(endpoint)
                        markSuccess(key, endpoint)
                        return result
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: NodeException) {
                        throw e
                    } catch (e: NodeTransportException) {
                        markTransportFailure(key, endpoint, hasFallback = true)
                        lastError = e
                        // Switch to relay immediately after the first LAN transport failure.
                        break
                    }
                }
            }
            for (endpoint in prioritized.filter { it.isRelay }) {
                try {
                    val result = attempt(endpoint)
                    markSuccess(key, endpoint)
                    return result
                } catch (e: CancellationException) {
                    throw e
                } catch (e: NodeException) {
                    throw e
                } catch (e: NodeTransportException) {
                    lastError = e
                }
            }
        } else {
            for (endpoint in prioritized) {
                try {
                    val result = attempt(endpoint)
                    markSuccess(key, endpoint)
                    return result
                } catch (e: CancellationException) {
                    throw e
                } catch (e: NodeException) {
                    throw e
                } catch (e: NodeTransportException) {
                    markTransportFailure(key, endpoint, hasFallback = false)
                    lastError = e
                }
            }
        }
        throw lastError ?: NodeTransportException("Agent Node is unreachable.")
    }

    suspend fun <T> runFor(paired: PairedNode, attempt: suspend (NodeEndpoint) -> T): T =
        run(paired.nodeId, paired.endpoints, attempt)

    companion object {
        const val LAN_COOLDOWN_MS = 60_000L
    }
}
