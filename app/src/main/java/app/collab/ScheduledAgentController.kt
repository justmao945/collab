package app.collab

import androidx.lifecycle.viewModelScope
import app.collab.schedule.ScheduledAgentModelConfig
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch

/** Persists the standalone scheduled-task agent model choice; the settings flow updates UI state. */
fun CollabViewModel.saveScheduledAgentModel(
    providerId: String,
    modelId: String,
    effort: String,
    onResult: (Result<Unit>) -> Unit = {},
) {
    viewModelScope.launch {
        val stores = container.stores
        if (stores == null) {
            onResult(Result.failure(IllegalStateException("Local database is not ready")))
            return@launch
        }
        val result = try {
            stores.settings.saveScheduledAgentModel(
                ScheduledAgentModelConfig(providerId, modelId, effort),
            )
            Result.success(Unit)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Result.failure(e)
        }
        onResult(result)
    }
}
