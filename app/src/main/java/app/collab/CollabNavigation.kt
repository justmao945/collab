package app.collab

import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

internal fun AppRoute.isProviderRoute(): Boolean =
    this == AppRoute.LargeModels || this is AppRoute.ProviderDetail

internal fun CollabViewModel.updateDraftValue(value: String) {
    _uiState.update { it.copy(draft = value) }
    savedStateHandle[CollabViewModel.KEY_DRAFT] = value
}

internal fun CollabViewModel.submitDraft() {
    val text = _uiState.value.draft.trim()
    if (text.isEmpty()) return
    _uiState.update { it.copy(draft = "") }
    savedStateHandle[CollabViewModel.KEY_DRAFT] = ""
    viewModelScope.launch {
        // Check the saved key inside sendPrompt (source of truth); the cached UI presence map may
        // not have emitted yet right after startup.
        val result = container.sendPrompt(text)
        if (result.isFailure) {
            val message = uiErrorText(result.exceptionOrNull())
            _uiState.update { current ->
                if (current.draft.isBlank()) {
                    savedStateHandle[CollabViewModel.KEY_DRAFT] = text
                    current.copy(draft = text, message = message)
                } else {
                    current.copy(message = message)
                }
            }
        }
    }
}

internal fun CollabViewModel.applyAppLockEnabled(enabled: Boolean) {
    container.appLockController.setEnabled(enabled)
    viewModelScope.launch {
        val stores = container.stores ?: return@launch
        stores.settings.setAppLockEnabled(enabled)
    }
}

internal fun CollabViewModel.maybeRefreshRoute(route: AppRoute) {
    val sync = container.sync ?: return
    sync.watchWorker((route as? AppRoute.WorkerDetail)?.workerId)
    if (_uiState.value.pairedNodes.isEmpty()) return
    if (route == AppRoute.Node || route == AppRoute.Agents || route == AppRoute.ChildAgents ||
        route is AppRoute.ChildAgentGroup || route is AppRoute.WorkerDetail
    ) {
        viewModelScope.launch { sync.refreshNow() }
    }
}

internal fun CollabViewModel.navigateBackRoute(): Boolean {
    val current = _uiState.value.route
    val parent = when (current) {
        is AppRoute.ProviderDetail -> savedStateHandle.get<String>(CollabViewModel.KEY_PROVIDER_PARENT)
            ?.let { RouteCodec.decode(it) } ?: RouteCodec.parent(current)
        is AppRoute.ChildAgentDetail -> RouteCodec.childAgentBackParent(
            savedStateHandle.get<String>(CollabViewModel.KEY_CHILD_AGENT_PARENT),
        )
        else -> RouteCodec.parent(current)
    } ?: return false
    navigate(parent)
    return true
}
