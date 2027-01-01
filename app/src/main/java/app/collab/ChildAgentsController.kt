package app.collab

import app.collab.model.ChildAgentExecutorId
import app.collab.model.NodeAgentDetail
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch

/**
 * Owns the child-agent detail fetch lifecycle and the phone-local selected-executor preference
 * (one executor for all tiers, with a legacy small-tier fallback when reading). Detail data stays
 * in memory only; only the executor preference is persisted via SettingsStore.
 */
internal class ChildAgentsController(
    private val scope: CoroutineScope,
    private val fetchDetail: suspend (String, String?) -> Result<NodeAgentDetail>,
    private val saveExecutor: suspend (ChildAgentExecutorId) -> Unit,
    private val currentRoute: () -> AppRoute,
    private val update: ((CollabUiState) -> CollabUiState) -> Unit,
    private val errorText: (Throwable?) -> UiText,
    private val setMessage: (UiText) -> Unit,
) {
    private var detailJob: Job? = null
    private var loadedDetailKey: Pair<String, String?>? = null

    fun cancelDetail() {
        detailJob?.cancel()
        detailJob = null
    }

    fun loadDetail(agentId: String, nodeId: String? = null) {
        detailJob?.cancel()
        val key = agentId to nodeId
        var hasCached = false
        update { current ->
            val cached = current.childAgentDetail?.takeIf {
                it.id == agentId && loadedDetailKey == key
            }
            hasCached = cached != null
            current.copy(
                childAgentDetail = cached,
                childAgentDetailLoading = cached == null,
                childAgentDetailError = null,
            )
        }
        detailJob = scope.launch {
            val result = fetchDetail(agentId, nodeId)
            if (currentRoute() != AppRoute.ChildAgentDetail(agentId, nodeId)) return@launch
            val detail = result.getOrNull()
            if (detail != null) {
                loadedDetailKey = key
                update {
                    it.copy(
                        childAgentDetail = detail,
                        childAgentDetailLoading = false,
                        childAgentDetailError = null,
                    )
                }
            } else {
                update { current ->
                    if (hasCached && current.childAgentDetail != null) {
                        current.copy(childAgentDetailLoading = false)
                    } else {
                        current.copy(
                            childAgentDetail = null,
                            childAgentDetailLoading = false,
                            childAgentDetailError = errorText(result.exceptionOrNull()),
                        )
                    }
                }
            }
        }
    }

    fun selectExecutor(executor: ChildAgentExecutorId) {
        scope.launch {
            runCatching { saveExecutor(executor) }
                .onFailure { setMessage(errorText(it)) }
        }
    }
}
