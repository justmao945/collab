package app.collab

import androidx.lifecycle.viewModelScope
import app.collab.model.ChildTierModelOverride
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

/**
 * Persists one phone-local built-in tier model/effort override. A null [modelId] clears the tier
 * back to the Node configuration; the settings flow refreshes [CollabUiState].
 */
fun CollabViewModel.saveBuiltinTierModelOverride(
    tierId: String,
    modelId: String?,
    effort: String?,
    onResult: (Result<Unit>) -> Unit = {},
) {
    viewModelScope.launch {
        val stores = container.stores
        if (stores == null) {
            onResult(Result.failure(IllegalStateException("Local database is not ready")))
            return@launch
        }
        val result = try {
            val override = modelId?.let { ChildTierModelOverride(it, effort?.trim().orEmpty()) }
            stores.settings.saveBuiltinTierModelOverride(tierId, override)
            Result.success(Unit)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Result.failure(e)
        }
        onResult(result)
    }
}

/** Fetches Node-side provider key configuration for the child-tier model picker. */
fun CollabViewModel.loadNodeProvidersForModelPicker(nodeId: String? = null) {
    viewModelScope.launch {
        _uiState.update { it.copy(nodeModelProviders = emptyMap()) }
        val providers = container.fetchNodeProviders(nodeId).getOrNull() ?: return@launch
        val statuses = providers.mapNotNull { provider ->
            provider.id.trim().takeIf { it.isNotEmpty() }?.let { it to provider.configured }
        }.toMap()
        _uiState.update { current ->
            current.copy(nodeModelProviders = current.nodeModelProviders + statuses)
        }
    }
}
