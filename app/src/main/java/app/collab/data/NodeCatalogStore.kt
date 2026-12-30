package app.collab.data

import app.collab.model.NodeAgent
import app.collab.model.ProjectInfo
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.map

/**
 * In-memory per-node read-only projects/agents cache. Replaced on each poll; never persisted.
 * Keys are nodeIds; unknown nodes expose empty lists.
 */
class NodeCatalogStore {
    private val lock = Any()
    private val _projectsByNode = MutableStateFlow<Map<String, List<ProjectInfo>>>(emptyMap())
    val projectsByNode: StateFlow<Map<String, List<ProjectInfo>>> = _projectsByNode.asStateFlow()
    private val _agentsByNode = MutableStateFlow<Map<String, List<NodeAgent>>>(emptyMap())
    val agentsByNode: StateFlow<Map<String, List<NodeAgent>>> = _agentsByNode.asStateFlow()

    fun projects(nodeId: String): List<ProjectInfo> =
        _projectsByNode.value[nodeId.trim()].orEmpty()

    fun agents(nodeId: String): List<NodeAgent> =
        _agentsByNode.value[nodeId.trim()].orEmpty()

    fun replace(nodeId: String, projects: List<ProjectInfo>, agents: List<NodeAgent>) {
        val key = nodeId.trim()
        if (key.isEmpty()) return
        synchronized(lock) {
            val nextProjects = projects.filter { it.id.isNotBlank() }
            val nextAgents = agents.filter { it.id.isNotBlank() }
            if (_projectsByNode.value[key] != nextProjects) {
                _projectsByNode.value = _projectsByNode.value + (key to nextProjects)
            }
            if (_agentsByNode.value[key] != nextAgents) {
                _agentsByNode.value = _agentsByNode.value + (key to nextAgents)
            }
        }
    }

    fun replaceProjects(nodeId: String, projects: List<ProjectInfo>) {
        val key = nodeId.trim()
        if (key.isEmpty()) return
        val next = projects.filter { it.id.isNotBlank() }
        synchronized(lock) {
            if (_projectsByNode.value[key] != next) {
                _projectsByNode.value = _projectsByNode.value + (key to next)
            }
        }
    }

    fun replaceAgents(nodeId: String, agents: List<NodeAgent>) {
        val key = nodeId.trim()
        if (key.isEmpty()) return
        val next = agents.filter { it.id.isNotBlank() }
        synchronized(lock) {
            if (_agentsByNode.value[key] != next) {
                _agentsByNode.value = _agentsByNode.value + (key to next)
            }
        }
    }

    fun clear(nodeId: String) {
        val key = nodeId.trim()
        if (key.isEmpty()) return
        synchronized(lock) {
            if (_projectsByNode.value.containsKey(key)) {
                _projectsByNode.value = _projectsByNode.value - key
            }
            if (_agentsByNode.value.containsKey(key)) {
                _agentsByNode.value = _agentsByNode.value - key
            }
        }
    }

    fun clearAll() {
        synchronized(lock) {
            _projectsByNode.value = emptyMap()
            _agentsByNode.value = emptyMap()
        }
    }

    fun observeProjects(): Flow<List<ProjectInfo>> =
        projectsByNode.map { byNode -> byNode.values.flatten() }

    fun observeAgents(): Flow<List<NodeAgent>> =
        agentsByNode.map { byNode -> byNode.values.flatten() }
}
